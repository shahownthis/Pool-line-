package com.poolline.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

private val Bg = Color(0xFF141210)
private val Accent = Color(0xFFF57C00)
private val Card = Color(0xFF1F1B18)
private val Dim = Color(0xFF9A918A)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { PoolLineScreen() }
    }
}

@Composable
private fun PoolLineScreen() {
    val ctx = LocalContext.current
    val settings = remember { Settings(ctx) }
    val running by OverlayService.running.collectAsState()

    var overlayOk by remember { mutableStateOf(AndroidSettings.canDrawOverlays(ctx)) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) overlayOk = AndroidSettings.canDrawOverlays(ctx)
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    val projectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val i = Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_START)
                .putExtra(OverlayService.EXTRA_CODE, res.resultCode)
                .putExtra(OverlayService.EXTRA_DATA, res.data)
            ctx.startForegroundService(i)
        } else Toast.makeText(ctx, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
    }
    fun requestProjection() {
        val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { requestProjection() }

    fun onStartStop() {
        if (running) {
            ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
            return
        }
        if (!AndroidSettings.canDrawOverlays(ctx)) {
            ctx.startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) else requestProjection()
    }

    var thickness by remember { mutableStateOf(settings.thickness) }
    var opacity by remember { mutableStateOf(settings.opacity) }
    var fps by remember { mutableStateOf(settings.fps.toFloat()) }
    var white by remember { mutableStateOf(settings.whiteThreshold.toFloat()) }
    var colorIdx by remember { mutableStateOf(settings.colorIndex.coerceIn(0, 1)) }

    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("PoolLine", color = Accent, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 24.dp))
            Text("Auto-detect aim line extender", color = Dim, fontSize = 14.sp)

            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StatusRow("Display over other apps", overlayOk, if (overlayOk) "Granted" else "Needed")
                StatusRow("Screen capture", running, if (running) "Active" else "Asked on start")
            }

            Button(
                onClick = { onStartStop() },
                modifier = Modifier.fillMaxWidth().height(64.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(containerColor = if (running) Color(0xFF8E2D1F) else Accent, contentColor = Color.White)
            ) {
                Text(if (running) "STOP" else "START AUTO-DETECT", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }

            OutlinedButton(
                onClick = {
                    if (running) ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_TOGGLE_CALIBRATION))
                    else Toast.makeText(ctx, "Start auto-detect first, then calibrate", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.5.dp, Accent),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Accent)
            ) { Text("Calibrate Table Border (open / save)", fontWeight = FontWeight.SemiBold) }

            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).padding(16.dp)) {
                Text("Cue-ball path style", color = Color.White, fontWeight = FontWeight.SemiBold)
                Row(Modifier.padding(top = 8.dp, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Settings.COLORS.forEachIndexed { i, c ->
                        Box(
                            Modifier.size(44.dp).clip(CircleShape).background(Color(c))
                                .border(if (i == colorIdx) 3.dp else 1.dp, if (i == colorIdx) Color.White else Dim, CircleShape)
                                .clickable { colorIdx = i; settings.colorIndex = i }
                        )
                    }
                }
                Text(Settings.COLOR_NAMES[colorIdx] + " \u2022 object-ball path is always orange", color = Dim, fontSize = 12.sp)

                Param("Line thickness: ${"%.1f".format(thickness)} dp", thickness, 1f..8f) { thickness = it; settings.thickness = it }
                Param("Line opacity: ${(opacity * 100).toInt()}%", opacity, 0.3f..1f) { opacity = it; settings.opacity = it }
                Param("Scan rate: ${fps.toInt()} FPS", fps, 2f..10f, steps = 7) { fps = it; settings.fps = it.toInt() }
                Param("White brightness threshold: ${white.toInt()}", white, 150f..255f) { white = it; settings.whiteThreshold = it.toInt() }
                Text("Lower the threshold if the ghost circle or its branches are missed; raise it if table markings are picked up.", color = Dim, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean, status: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(if (ok) Color(0xFF4CAF50) else Color(0xFF8A817A)))
        Text(label, color = Color.White, modifier = Modifier.padding(start = 10.dp).weight(1f))
        Text(status, color = Dim, fontSize = 13.sp)
    }
}

@Composable
private fun Param(label: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int = 0, onChange: (Float) -> Unit) {
    Text(label, color = Color.White, modifier = Modifier.padding(top = 12.dp))
    Slider(
        value = value, onValueChange = onChange, valueRange = range, steps = steps,
        colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Color(0xFF3A332C))
    )
}
