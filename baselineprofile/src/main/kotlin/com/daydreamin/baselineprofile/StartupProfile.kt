package com.daydreamin.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What a listener does first: open the app (through first run), scroll Home, visit each tab, play a song, open the player, a vibe, a room and the account. */
@RunWith(AndroidJUnit4::class)
class StartupProfile {
    @get:Rule val rule = BaselineProfileRule()

    @Test
    fun generate() = rule.collect(packageName = "com.daydreamin.app", includeInStartupProfile = true) {
        pressHome()
        // Asked on first run otherwise, over the screens being recorded.
        device.executeShellCommand("pm grant com.daydreamin.app android.permission.POST_NOTIFICATIONS")
        startActivityAndWait()
        device.finishFirstRun()
        device.wait(Until.hasObject(By.text("Library")), 20_000)
        device.scrollMain()
        for (tab in listOf("Search", "Library", "Profile", "Home")) {
            device.findObject(By.text(tab))?.click() ?: continue
            device.waitForIdle()
            device.scrollMain()
        }
        device.playSomething()
        device.visitDialogs()
    }
}

private fun UiDevice.finishFirstRun() {
    for (button in listOf("Get started", "Skip", "Start listening")) {
        wait(Until.findObject(By.text(button)), 8_000)?.click() ?: return
        waitForIdle()
    }
}

private fun UiDevice.scrollMain() {
    // Plain swipes rather than a found list: screens recompose as songs load, which would leave a found list stale.
    val x = displayWidth / 2
    repeat(2) { swipe(x, displayHeight * 3 / 4, x, displayHeight / 4, 12); waitForIdle() }
    swipe(x, displayHeight / 4, x, displayHeight * 3 / 4, 12)
    waitForIdle()
}

/** A song from Search, then the player: opened, closed, its lyrics, its queue. Skipped where something doesn't show (no connection). */
private fun UiDevice.playSomething() {
    findObject(By.text("Search"))?.click() ?: return
    wait(Until.findObject(By.clazz("android.widget.EditText")), 5_000)?.let { it.click(); it.text = "Bohemian Rhapsody" } ?: return
    pressEnter()
    wait(Until.findObject(By.textContains("Queen")), 15_000)?.click() ?: return
    Thread.sleep(4_000)
    // The keyboard covers the mini player.
    if (executeShellCommand("dumpsys input_method").contains("mInputShown=true")) { pressBack(); Thread.sleep(1_000) }
    if (!hasObject(By.desc("Queue"))) click(displayWidth * 3 / 10, displayHeight * 85 / 100) // the mini player
    if (wait(Until.hasObject(By.desc("Queue")), 5_000) != true) return
    for (button in listOf("Lyrics", "Queue", "More")) {
        findObject(By.desc(button))?.click() ?: continue
        Thread.sleep(1_500)
        pressBack()
        Thread.sleep(800)
    }
    if (hasObject(By.desc("Queue"))) { pressBack(); Thread.sleep(1_000) }
    click(displayWidth * 3 / 10, displayHeight * 85 / 100)
    Thread.sleep(1_500)
    pressBack()
    Thread.sleep(1_000)
}

private fun UiDevice.visitDialogs() {
    findObject(By.text("Home"))?.click() ?: return
    Thread.sleep(1_000)
    for (i in 1..6) { if (hasObject(By.text("What's the vibe?"))) break; swipe(displayWidth / 2, displayHeight * 2 / 3, displayWidth / 2, displayHeight / 3, 20); waitForIdle() }
    findObject(By.text("What's the vibe?"))?.let { it.click(); Thread.sleep(1_500); scrollMain(); pressBack(); Thread.sleep(800) }
    findObject(By.text("Profile"))?.click() ?: return
    Thread.sleep(1_000)
    scrollMain()
    swipe(displayWidth / 2, displayHeight * 3 / 4, displayWidth / 2, displayHeight / 4, 12)
    Thread.sleep(800)
    for (row in listOf("Sync your devices", "Settings")) {
        findObject(By.text(row))?.let { it.click(); Thread.sleep(1_200); pressBack(); Thread.sleep(800) }
    }
}
