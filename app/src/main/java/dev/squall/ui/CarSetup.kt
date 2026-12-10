package dev.squall.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.squall.CarAccess
import kotlinx.coroutines.delay

/**
 * Settings → Android Auto. Walks through the one-time wireless debugging pairing that lets Squall
 * install itself in a way Android Auto accepts on real cars, with a live check mark on every step.
 */
@Composable
internal fun CarAccessSection() {
    val ctx = LocalContext.current
    if (dev.squall.BuildConfig.PLAY) {
        // Android Auto trusts apps installed from Google Play, so there's nothing to set up.
        Text(
            "Squall Radar works in the car, with the radar map, follow mode and radar picker.",
            color = TextDim, fontSize = 12.sp,
        )
        OpenAndroidAutoButton()
        return
    }
    if (!CarAccess.SUPPORTED) {
        Text(
            "Squall Radar works in the car, with the radar map, follow mode and radar picker. " +
                "On a real car, Android Auto only lists apps it trusts the source of. The GitHub build of Squall " +
                "can set this up for itself; this build can't.",
            color = TextDim, fontSize = 12.sp,
        )
        OpenAndroidAutoButton()
        return
    }

    if (Build.VERSION.SDK_INT < 30 && !CarAccess.carReady(ctx)) {
        Text(
            "Squall Radar works in the car, but on a real car Android Auto only lists apps it trusts the source of. " +
                "Squall can set that up for itself on Android 11 or newer; this phone runs an older Android.",
            color = TextDim, fontSize = 12.sp,
        )
        OpenAndroidAutoButton()
        return
    }

    // Re-read everything when coming back from Settings, and every couple of seconds while open.
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose {} }
    LaunchedEffect(Unit) { while (true) { delay(2000); tick++ } }
    val ready = remember(tick) { CarAccess.carReady(ctx) }
    val paired = remember(tick) { CarAccess.paired(ctx) }
    val devOn = remember(tick) { CarAccess.developerOptionsOn(ctx) }
    val wifi = remember(tick) { CarAccess.onWifi(ctx) }
    val notifOk = remember(tick) {
        Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    var busy by remember { mutableStateOf(false) }

    when {
        ready && paired -> {
            Status(true, "Squall is set up for your car", "It shows in Android Auto, and updates keep it there.")
            Hint("Not on the car screen? Add it under Customize launcher in Android Auto's settings.")
            OpenAndroidAutoButton()
            KeepPairedToggle(tick)
            return
        }
        paired -> {
            Status(false, "Squall is off the car screen", "It was installed in a way Android Auto doesn't accept. One tap fixes it.")
            Button(
                enabled = !busy,
                onClick = {
                    busy = true
                    Thread {
                        val err = runCatching { CarAccess.fixNow(ctx.applicationContext) }.exceptionOrNull()
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            busy = false
                            if (err != null) {
                                Toast.makeText(ctx, "Couldn't reach wireless debugging. Connect to Wi-Fi and turn it on, then try again.", Toast.LENGTH_LONG).show()
                                CarAccess.openWirelessDebugging(ctx)
                            } else {
                                Toast.makeText(ctx, "Tap Install on the next screen", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.start()
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text(if (busy) "Working…" else "Fix car access", color = Color(0xFF0B0F14)) }
            Hint("Needs Wi-Fi. If it asks, turn on Wireless debugging, then come back and tap Fix car access again.")
            return
        }
        ready -> Status(true, "Squall shows in Android Auto now",
            "Updates from inside Squall would take it off the car screen again. Set up car access once to keep it there.")
        else -> Status(false, "Squall isn't on your car screen yet",
            "Android Auto only lists apps from the Play Store on a real car. Squall can fix this itself, using a " +
                "phone setting called Wireless debugging. It takes about two minutes, once.")
    }

    Step(1, devOn, "Turn on Developer options",
        "Tap the button, find Build number (sometimes under Software information) and tap it 7 times. " +
            "Enter your PIN if asked, then come back.") {
        OutlinedButton(onClick = { CarAccess.openAboutPhone(ctx) }) { Text("Open About phone", color = Color.White) }
    }
    Step(2, wifi, "Connect to Wi-Fi", "Wireless debugging only works on Wi-Fi. Any network is fine, such as your home Wi-Fi.") {}
    Step(3, notifOk, "Allow Squall's notifications", "You'll type a code into a notification from Squall.") {
        if (!notifOk && Build.VERSION.SDK_INT >= 33) {
            OutlinedButton(onClick = { askNotif.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Allow notifications", color = Color.White) }
        }
    }
    Step(4, false, "Pair Squall with your phone",
        "Tap Start. In the list that opens:\n" +
            "• Turn on Wireless debugging. If it asks, tick \"Always allow on this network\" and tap Allow.\n" +
            "• Tap the words Wireless debugging, then \"Pair device with pairing code\".\n" +
            "• Pull down Squall's notification, tap Enter code and type the 6-digit code.\n" +
            "• Tap Install (or Update) on the screen that pops up. Done!") {
        KeepPairedToggle(tick)
        Button(
            enabled = devOn && wifi && notifOk,
            onClick = { CarAccess.startPairing(ctx) },
            colors = ButtonDefaults.buttonColors(containerColor = Accent),
        ) { Text("Start", color = Color(0xFF0B0F14)) }
    }
    Hint(
        "Wireless debugging only lets Squall talk to your own phone, to install its updates. You can turn it off " +
            "afterwards; Squall switches it on for a moment when it installs an update, then off again."
    )
}

@Composable
private fun Status(ok: Boolean, title: String, body: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
        Text(if (ok) "✓" else "!", color = if (ok) Accent else Color(0xFFFBBF24), fontSize = 16.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.width(22.dp))
        Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
    Text(body, color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 10.dp))
}

@Composable
private fun Step(n: Int, done: Boolean, title: String, body: String, action: @Composable () -> Unit) {
    Row(Modifier.padding(bottom = 12.dp)) {
        Box(
            Modifier.size(22.dp).background(if (done) Accent else Color(0xFF263040), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (done) "✓" else "$n", color = if (done) Color(0xFF0B0F14) else Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (!done) {
                Text(body, color = TextDim, fontSize = 12.5.sp, modifier = Modifier.padding(top = 2.dp, bottom = 4.dp))
                action()
            }
        }
    }
}

@Composable
private fun Hint(t: String) = Text(t, color = TextDim, fontSize = 11.5.sp, modifier = Modifier.padding(top = 2.dp, bottom = 6.dp))

@Composable
private fun OpenAndroidAutoButton() {
    val ctx = LocalContext.current
    OutlinedButton(onClick = {
        val i = Intent("com.google.android.projection.gearhead.SETTINGS").setPackage("com.google.android.projection.gearhead")
        runCatching { ctx.startActivity(i) }.onFailure {
            Toast.makeText(ctx, "Android Auto isn't installed on this phone", Toast.LENGTH_LONG).show()
        }
    }) { Text("Open Android Auto settings", color = Color.White) }
}

/** Android forgets wireless debugging pairings after 7 days; this keeps them, phone-wide. */
@Composable
private fun KeepPairedToggle(tick: Int) {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(CarAccess.keepPaired(ctx)) }
    val kept = remember(tick, on) { CarAccess.pairingKept(ctx) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Keep Squall paired", color = Color.White, fontSize = 14.sp)
            Text(
                "Android forgets wireless debugging pairings after 7 days, and you'd have to pair again. This turns that " +
                    "off for the whole phone, so computers and apps you've paired stay paired too." +
                    if (on && !kept) " It takes effect once Squall is paired." else "",
                color = TextDim, fontSize = 11.5.sp,
            )
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = on,
            onCheckedChange = { on = it; CarAccess.setKeepPaired(ctx, it) },
            colors = SwitchDefaults.colors(checkedTrackColor = Accent),
        )
    }
}
