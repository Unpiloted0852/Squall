package dev.squall

import android.content.Context
import java.io.File

/** The F-Droid build has no built-in adb client; see the GitHub build's CarAccess. */
object CarAccess {
    const val SUPPORTED = false
    fun carReady(ctx: Context) = false
    fun paired(ctx: Context) = false
    fun developerOptionsOn(ctx: Context) = false
    fun onWifi(ctx: Context) = false
    fun openWirelessDebugging(ctx: Context) {}
    fun openAboutPhone(ctx: Context) {}
    fun startPairing(ctx: Context) {}
    fun fixNow(ctx: Context) {}
    fun install(ctx: Context, apk: File) {}
    fun keepPaired(ctx: Context) = false
    fun pairingKept(ctx: Context) = false
    fun setKeepPaired(ctx: Context, on: Boolean) {}
    class PairingLost : Exception()
}
