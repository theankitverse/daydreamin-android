package com.daydreamin.app.data.cloud

import com.daydreamin.app.AppGraph
import com.daydreamin.app.data.recommend.Vibes
import com.daydreamin.app.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

data class AccountState(
    /** Null when signed out. */
    val email: String? = null,
    val uid: String? = null,
    /** Signed in with Google, so there may be no password. */
    val google: Boolean = false,
    val syncing: Boolean = false,
    val syncedAtMs: Long = 0,
    /** Why the last sync didn't work, fit to show. */
    val problem: String? = null,
)

/**
 * Your Daydreamin account. Entirely optional: signed out, nothing leaves the device and the app is
 * just what it always was. Signed in, likes, playlists, history and vibes are kept the same on
 * every device you sign in on.
 */
object Account {
    private const val TAG = "Account"
    /** How often to look for news from your other devices while the app runs. One read each time. */
    private const val LOOK_EVERY_MS = 10 * 60_000L
    /** History changes with every song: sent in batches, not one by one. */
    private const val HISTORY_AFTER_MS = 5 * 60_000L

    @Serializable
    private data class Kept(val uid: String, val email: String, val refreshToken: String, val syncedAtMs: Long = 0, val google: Boolean = false)

    private val _state = MutableStateFlow(AccountState())
    val state: StateFlow<AccountState> = _state
    private val api = CloudApi()
    private val lock = Mutex()
    private val tokenLock = Mutex()
    @Volatile private var session: Session? = null
    private var keeper: Job? = null
    private lateinit var file: File
    private lateinit var library: LibrarySync

    private object Local : LocalLibrary {
        override suspend fun read(): SyncedLibrary { awaitVibes(); return AppGraph.prefs.syncedLibrary().copy(vibes = Vibes.state.value.recent) }
        override suspend fun update(change: (SyncedLibrary) -> SyncedLibrary): SyncedLibrary {
            awaitVibes()
            // Two stores, each changed in one step; every kind of thing is merged on its own, so that's safe.
            val rest = AppGraph.prefs.updateSynced(change)
            return rest.copy(vibes = Vibes.updateSynced { change(SyncedLibrary(vibes = it)).vibes })
        }
        private suspend fun awaitVibes() { while (!Vibes.isLoaded) delay(50) }
    }

    fun init(filesDir: File) {
        file = File(filesDir, "account.json")
        library = LibrarySync(api, Local, File(filesDir, "sync.json"))
        AppGraph.appScope.launch(Dispatchers.IO) {
            val kept = runCatching { file.takeIf { it.exists() }?.let { Json.decodeFromString<Kept>(it.readText()) } }.getOrNull() ?: return@launch
            session = Session(kept.uid, kept.email, kept.refreshToken, "", 0)
            _state.value = AccountState(kept.email, kept.uid, kept.google, syncedAtMs = kept.syncedAtMs)
            keepInStep()
        }
    }

    suspend fun signUp(email: String, password: String) = enter(api.signUp(email, password))
    suspend fun signIn(email: String, password: String) = enter(api.signIn(email, password))
    suspend fun signInWithGoogle(googleToken: String) = enter(api.signInWithGoogle(googleToken), google = true)
    suspend fun sendPasswordReset(email: String) = api.sendPasswordReset(email)

    private suspend fun enter(s: Session, google: Boolean = false) {
        session = s
        _state.value = AccountState(s.email, s.uid, google)
        withContext(Dispatchers.IO) { keep(s) }
        keepInStep()
    }

    /** The library stays on this device; it just stops following the others. */
    suspend fun signOut() {
        com.daydreamin.app.data.together.ListenTogether.leave()
        com.daydreamin.app.data.devices.MyDevices.leave()
        keeper?.cancel()
        lock.withLock {
            session = null
            withContext(Dispatchers.IO) { file.delete(); library.forget() }
            _state.value = AccountState()
        }
    }

    /** Deletes the account and everything stored with it. Asks for the password again, as Firebase wants a fresh sign-in for this. */
    suspend fun delete(password: String) {
        val email = _state.value.email ?: return
        delete(api.signIn(email, password))
    }

    /** The same, having signed in with Google again. */
    suspend fun deleteWithGoogle(googleToken: String) {
        // (Checked first: signing in with another address would make an account for it.)
        if (!emailIn(googleToken).equals(_state.value.email, ignoreCase = true)) throw CloudException("OTHER_ACCOUNT", "That's a different Google account. Choose ${_state.value.email}.")
        delete(api.signInWithGoogle(googleToken))
    }

    internal fun emailIn(googleToken: String): String? = runCatching {
        val body = java.util.Base64.getUrlDecoder().decode(googleToken.split('.')[1])
        (Json.parseToJsonElement(String(body)) as kotlinx.serialization.json.JsonObject)["email"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content }
    }.getOrNull()

    private suspend fun delete(fresh: Session) {
        if (fresh.uid != session?.uid) throw CloudException("OTHER_ACCOUNT", "That's a different account.")
        com.daydreamin.app.data.together.ListenTogether.leave()
        com.daydreamin.app.data.devices.MyDevices.leave()
        keeper?.cancel()
        try {
            lock.withLock {
                withContext(Dispatchers.IO) { api.wipe(fresh, api.changed(fresh, null).map { it.name }) }
                com.daydreamin.app.data.together.RoomApi { fresh.idToken }.let { rooms -> runCatching { rooms.delete("devices/${fresh.uid}") } }
                api.deleteAccount(fresh)
            }
        } catch (e: Throwable) {
            // Still signed in: carry on as before, not relying on what the cloud held, as some of it may be gone.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { lock.withLock { library.forget() } }
            com.daydreamin.app.data.devices.MyDevices.stay()
            keepInStep()
            throw e
        }
        signOut()
    }

    /** A session whose token still works. Null when signed out. */
    suspend fun fresh(): Session? = tokenLock.withLock {
        val s = session ?: return null
        if (s.idToken.isNotEmpty() && System.currentTimeMillis() < s.expiresAtMs) return s
        val renewed = api.refresh(s)
        if (session?.uid != s.uid) return null // signed out meanwhile
        session = renewed
        if (renewed.refreshToken != s.refreshToken) withContext(Dispatchers.IO) { keep(renewed) }
        renewed
    }

    fun syncSoon() { AppGraph.appScope.launch { sync() } }

    suspend fun sync() = lock.withLock {
        if (session == null) return@withLock
        _state.update { it.copy(syncing = true) }
        try {
            val s = fresh() ?: return@withLock
            withContext(Dispatchers.IO) { library.sync(s) }
            _state.update { it.copy(syncedAtMs = System.currentTimeMillis(), problem = null) }
            withContext(Dispatchers.IO) { keep(session ?: s) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudException) {
            Log.w(TAG, "sync: ${e.code}")
            _state.update { it.copy(problem = e.message) }
        } catch (e: java.io.IOException) {
            // Offline is ordinary: it goes out with the next round.
            Log.d(TAG, "sync: ${e.message}")
            _state.update { it.copy(problem = "Waiting for a connection.") }
        } catch (e: Exception) {
            Log.w(TAG, "sync failed", e)
            _state.update { it.copy(problem = "Sync didn't work this time. It'll try again.") }
        } finally {
            _state.update { it.copy(syncing = false) }
        }
    }

    @OptIn(FlowPreview::class)
    private fun keepInStep() {
        keeper?.cancel()
        keeper = AppGraph.appScope.launch {
            launch { while (true) { sync(); delay(LOOK_EVERY_MS) } }
            val prefs = AppGraph.prefs
            launch {
                combine(prefs.likedSongs, prefs.playlists, Vibes.state.map { it.recent }) { a, b, c -> Triple(a, b, c) }
                    .distinctUntilChanged().drop(1).debounce(4_000).collect { syncIfNews() }
            }
            launch { prefs.history.distinctUntilChanged().drop(1).collect { if (historyWaits?.isActive != true) historyWaits = launch { delay(HISTORY_AFTER_MS); syncIfNews() } } }
        }
    }
    private var historyWaits: Job? = null

    /** (What sync itself just brought in isn't news.) */
    private suspend fun syncIfNews() { val uid = session?.uid ?: return; if (library.hasNews(uid)) sync() }

    private fun keep(s: Session) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(Json.encodeToString(Kept(s.uid, s.email, s.refreshToken, _state.value.syncedAtMs, _state.value.google)))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}
