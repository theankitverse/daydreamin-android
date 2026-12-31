package com.daydreamin.app.platform

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Composable
import com.daydreamin.app.DaydreaminApp
import com.daydreamin.app.ui.components.Toaster

actual object Log {
    actual fun d(tag: String, msg: String) { android.util.Log.d(tag, msg) }
    actual fun i(tag: String, msg: String) { android.util.Log.i(tag, msg) }
    actual fun w(tag: String, msg: String, tr: Throwable?) { android.util.Log.w(tag, msg, tr) }
    actual fun e(tag: String, msg: String, tr: Throwable?) { android.util.Log.e(tag, msg, tr) }
}

actual fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()

private val startedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()
actual fun steadyMillis(): Long = startedAt + SystemClock.elapsedRealtime()

actual fun isOnline(): Boolean {
    val cm = DaydreaminApp.instance.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return cm.activeNetworkInfo?.isConnected == true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

@Composable
actual fun BackHandler(enabled: Boolean, onBack: () -> Unit) = androidx.activity.compose.BackHandler(enabled, onBack)

@Composable
actual fun PredictiveBackHandler(enabled: Boolean, onProgress: (Float) -> Unit, onCancel: () -> Unit, onBack: () -> Unit) {
    val progress = androidx.compose.runtime.rememberUpdatedState(onProgress)
    val cancel = androidx.compose.runtime.rememberUpdatedState(onCancel)
    val back = androidx.compose.runtime.rememberUpdatedState(onBack)
    androidx.activity.compose.PredictiveBackHandler(enabled) { swipe ->
        try {
            swipe.collect { progress.value(it.progress) }
            back.value()
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancel.value()
            throw e
        }
    }
}

actual fun openUrl(url: String, failMessage: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        DaydreaminApp.instance.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toaster.show(failMessage)
    }
}

actual fun shareText(text: String, copied: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    try {
        DaydreaminApp.instance.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Toaster.show("There's no app here to share with")
    }
}

private val awake by lazy {
    (DaydreaminApp.instance.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Daydreamin:together").apply { setReferenceCounted(false) }
}
private val wifiAwake by lazy {
    @Suppress("DEPRECATION")
    (DaydreaminApp.instance.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager)
        ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Daydreamin:together")?.apply { setReferenceCounted(false) }
}

actual fun keepAwake(on: Boolean) {
    // (Never for longer than a long evening, whatever happens to whoever asked.)
    runCatching {
        if (on) { awake.acquire(4 * 60 * 60_000L); wifiAwake?.acquire() }
        else { if (awake.isHeld) awake.release(); if (wifiAwake?.isHeld == true) wifiAwake?.release() }
    }.onFailure { Log.w("Platform", "keepAwake($on)", it) }
}

actual fun whenNetworkChanges(who: String, onChange: () -> Unit) = com.daydreamin.app.player.NetworkWatch.watchForChanges(DaydreaminApp.instance, who, onChange)

actual fun donateViaUpi(upiId: String) = com.daydreamin.app.ui.components.openUpiApp(DaydreaminApp.instance, upiId)

actual val supportsRenderEffectBlur: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

actual val isDesktop: Boolean = false

actual fun androidx.compose.ui.Modifier.onSecondaryClick(onClick: () -> Unit): androidx.compose.ui.Modifier = this
