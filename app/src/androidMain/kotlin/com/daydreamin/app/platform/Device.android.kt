package com.daydreamin.app.platform

import android.os.Build
import android.provider.Settings
import com.daydreamin.app.DaydreaminApp

@android.annotation.SuppressLint("HardwareIds")
actual fun thisDevice(): ThisDevice {
    val r = DaydreaminApp.instance.contentResolver
    val named = if (Build.VERSION.SDK_INT >= 25) runCatching { Settings.Global.getString(r, Settings.Global.DEVICE_NAME) }.getOrNull() else null
    val model = if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    return ThisDevice(named?.trim()?.ifBlank { null } ?: model, phone = true, mark = Settings.Secure.getString(r, Settings.Secure.ANDROID_ID).orEmpty())
}
