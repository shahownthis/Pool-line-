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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.roundToInt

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

    var maxBounces by remember { mutableStateOf(settings.maxBounces) }
    var objColorIdx by remember { mutableStateOf(settings.objectColorIndex.coerceIn(0, 1)) }
    var showCue by remember { mutableStateOf(settings.showCuePath) }
    var cueColorIdx by remember { mutableStateOf(settings.cueColorIndex.coerceIn(0, 1)) }
    var thickness by remember { mutableStateOf(settings.thickness) }
    var opacity by remember { mutableStateOf(settings.opacity) }
    var fps by remember { mutableStateOf(settings.fps.toFloat()) }
    var white by remember { mutableStateOf(settings.whiteThreshold.toFloat()) }

    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("PoolLine", color = Accent, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 24.dp))
            Text("Multi-cushion auto-detect line predictor", color = Dim, fontSize = 14.sp)

            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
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
                Param(
                    "Max bounces: $maxBounces (${if (maxBounces == 0) "straight to rail" else "multi-cushion"})",
                    maxBounces.toFloat(), 0f..6f, steps = 5
                ) {
                    val b = it.roundToInt().coerceIn(0, 6)
                    maxBounces = b
                    settings.maxBounces = b
                }

                Text("Object ball path (Branch A)", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                Row(
                    Modifier.padding(top = 8.dp, bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Settings.OBJECT_COLORS.forEachIndexed { i, c ->
                        ColorSwatch(color = Color(c), selected = i == objColorIdx) {
                            objColorIdx = i
                            settings.objectColorIndex = i
                        }
                    }
                    Text(Settings.OBJECT_COLOR_NAMES[objColorIdx], color = Dim, fontSize = 13.sp)
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Cue ball deflection path", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Switch(
                        checked = showCue,
                        onCheckedChange = { showCue = it; settings.showCuePath = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = Accent,
                            uncheckedThumbColor = Dim,
                            uncheckedTrackColor = Color(0xFF3A332C)
                        )
                    )
                }
                Row(
                    Modifier.padding(top = 6.dp, bottom = 6.dp).alpha(if (showCue) 1f else 0.4f),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Settings.CUE_COLORS.forEachIndexed { i, c ->
                        ColorSwatch(color = Color(c), selected = i == cueColorIdx, enabled = showCue) {
                            cueColorIdx = i
                            settings.cueColorIndex = i
                        }
                    }
                    Text(Settings.CUE_COLOR_NAMES[cueColorIdx], color = Dim, fontSize = 13.sp)
                }

                Param("Line thickness: ${"%.1f".format(thickness)} dp", thickness, 1f..8f) { thickness = it; settings.thickness = it }
                Param("Line opacity: ${(opacity * 100).toInt()}%", opacity, 0.3f..1f) { opacity = it; settings.opacity = it }
                Param("Scan rate: ${fps.toInt()} FPS", fps, 2f..10f, steps = 7) { fps = it; settings.fps = it.toInt() }
                Param("White brightness threshold: ${white.toInt()}", white, 140f..255f) { white = it; settings.whiteThreshold = it.toInt() }
                Text("Lower the threshold if the ghost circle or its branches are missed; raise it if table markings are picked up.", color = Dim, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ColorSwatch(color: Color, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(color)
            .border(if (selected) 3.dp else 1.dp, if (selected) Color.White else Dim, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
    )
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
