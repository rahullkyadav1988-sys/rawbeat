package co.naivo.rawbeat

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import co.naivo.rawbeat.analytics.HrvCalculator
import co.naivo.rawbeat.ble.BleStateBus
import co.naivo.rawbeat.ble.RawBeatBleService
import co.naivo.rawbeat.ble.RawPacketItem
import co.naivo.rawbeat.ble.TelemetryState
import co.naivo.rawbeat.data.PulseDatabase
import co.naivo.rawbeat.ui.RawBeatColors
import co.naivo.rawbeat.ui.RawBeatTheme
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : ComponentActivity() {

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestBlePermissions()
        setContent {
            RawBeatTheme {
                RawBeatApp()
            }
        }
    }

    private fun requestBlePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        if (perms.isNotEmpty()) permLauncher.launch(perms.toTypedArray())
    }
}

@Composable
private fun RawBeatApp() {
    val ctx = LocalContext.current
    val bleState by BleStateBus.state.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var demoMode by remember { mutableStateOf(false) }

    val activeState = remember(bleState, demoMode) {
        if (!demoMode) bleState
        else TelemetryState(
            status = "Demo Mode • Synthetic Data",
            connected = true,
            recording = true,
            demoMode = true,
            deviceName = "Demo Strap",
            liveBpm = 64,
            batteryPct = 88,
            rmssdMs = 68.4,
            sdnnMs = 52.1,
            rrLocked = true,
            crcValidCount = 120,
            totalPackets = 120,
            recentBpms = List(60) { i -> (66 + 18 * sin(i * 0.14)).roundToInt() },
            recentPackets = listOf(
                RawPacketItem("18:30:01", "0005", "0x28", 28, true, "AA 18 00 FF 28 02 ..."),
                RawPacketItem("18:30:00", "0003", "0x24", 16, true, "AA 0C 00 FC 24 D0 ..."),
            ),
        )
    }

    Scaffold(
        containerColor = RawBeatColors.Obsidian,
        bottomBar = {
            NavigationBar(containerColor = RawBeatColors.Card) {
                listOf("Home", "Live", "Breathe", "Diagnostics").forEachIndexed { idx, label ->
                    NavigationBarItem(
                        selected = tab == idx,
                        onClick = { tab = idx },
                        icon = { Text(label.take(1), fontWeight = FontWeight.Bold) },
                        label = { Text(label, fontSize = 11.sp) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(
                        painter = painterResource(id = R.drawable.rawbeat_logo),
                        contentDescription = "RawBeat logo",
                        modifier = Modifier.size(34.dp),
                    )
                    Column {
                        Text("RawBeat", color = RawBeatColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
                        Text(activeState.status, color = RawBeatColors.TextMuted, fontSize = 11.sp)
                    }
                }
                if (activeState.demoMode) {
                    Text(
                        "DEMO MODE",
                        color = RawBeatColors.Amber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .border(1.dp, RawBeatColors.Amber, CircleShape)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            when (tab) {
                0 -> HomeTab(activeState) { action ->
                    val intent = Intent(ctx, RawBeatBleService::class.java).apply { this.action = action }
                    ctx.startForegroundService(intent)
                }
                1 -> LiveZonesTab(activeState)
                2 -> BreatheTab(activeState.liveBpm)
                else -> DiagnosticsTab(
                    state = activeState,
                    demoMode = demoMode,
                    onToggleDemo = { demoMode = it },
                    onExportCsv = { shareFile(ctx, PulseDatabase(ctx).exportHrCsv(ctx), "text/csv") },
                    onExportDb = { shareFile(ctx, PulseDatabase(ctx).exportDatabaseCopy(ctx), "application/octet-stream") },
                )
            }
        }
    }
}

@Composable
private fun GlassCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(RawBeatColors.Card, RoundedCornerShape(16.dp))
            .border(1.dp, RawBeatColors.CardBorder, RoundedCornerShape(16.dp))
            .padding(14.dp),
        content = content,
    )
}

@Composable
private fun MetricRing(label: String, value: String, progress: Float, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(92.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 9.dp.toPx()
                drawArc(
                    color = Color(0x18FFFFFF),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = (progress.coerceIn(0f, 1f)) * 360f,
                    useCenter = false,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }
            Text(value, color = RawBeatColors.TextPrimary, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text(label, color = RawBeatColors.TextMuted, fontSize = 11.sp)
    }
}

@Composable
private fun HomeTab(state: TelemetryState, sendAction: (String) -> Unit) {
    val (strain, _) = HrvCalculator.computeZonesAndStrain(state.recentBpms)
    val crcPct = if (state.totalPackets > 0) "${(state.crcValidCount * 100 / state.totalPackets)}%" else "--"
    GlassCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            MetricRing("Recovery", if (state.demoMode) "78%" else "--", if (state.demoMode) 0.78f else 0.15f, if (state.demoMode) RawBeatColors.Recovery else RawBeatColors.Amber)
            MetricRing("Strain", "%.1f".format(strain), (strain / 21.0).toFloat(), RawBeatColors.Strain)
            MetricRing("Sleep", if (state.demoMode) "86%" else "--", if (state.demoMode) 0.86f else 0f, RawBeatColors.Sleep)
        }
    }
    GlassCard {
        Text("LIVE HEART RATE", color = RawBeatColors.TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(state.liveBpm?.toString() ?: "--", color = RawBeatColors.Cyan, fontSize = 44.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold)
            Text("BPM", color = RawBeatColors.TextMuted, modifier = Modifier.padding(bottom = 8.dp))
        }
        Text("Battery: ${state.batteryPct ?: "--"}%  •  CRC: $crcPct  •  ${if (state.rrLocked) "RR Locked" else "Awaiting RR lock"}", color = RawBeatColors.TextMuted, fontSize = 12.sp)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { sendAction(RawBeatBleService.ACTION_CONNECT) }, modifier = Modifier.weight(1f)) { Text("Connect") }
        Button(onClick = { sendAction(if (state.recording) RawBeatBleService.ACTION_RECORD_OFF else RawBeatBleService.ACTION_RECORD_ON) }, modifier = Modifier.weight(1f)) {
            Text(if (state.recording) "Stop" else "Record")
        }
        OutlinedButton(onClick = { sendAction(RawBeatBleService.ACTION_HISTORY_SYNC) }, modifier = Modifier.weight(1f)) { Text("Sync") }
    }
}

@Composable
private fun LiveZonesTab(state: TelemetryState) {
    val (strain, zones) = HrvCalculator.computeZonesAndStrain(state.recentBpms)
    GlassCard {
        Text("Live Waveform • Strain %.1f".format(strain), fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Canvas(Modifier.fillMaxWidth().height(120.dp)) {
            val pts = state.recentBpms
            if (pts.size >= 2) {
                val minV = pts.minOrNull()!!.toFloat() - 5f
                val maxV = pts.maxOrNull()!!.toFloat() + 5f
                val path = Path()
                pts.forEachIndexed { idx, v ->
                    val x = idx.toFloat() / (pts.size - 1) * size.width
                    val y = size.height - ((v - minV) / (maxV - minV).coerceAtLeast(1f)) * size.height
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color = RawBeatColors.Cyan, style = Stroke(3f, cap = StrokeCap.Round))
            }
        }
        Text("rMSSD: ${state.rmssdMs?.let { "%.1f ms".format(it) } ?: "--"}  •  SDNN: ${state.sdnnMs?.let { "%.1f ms".format(it) } ?: "--"}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = RawBeatColors.TextMuted)
    }
    GlassCard {
        Text("Karvonen Heart Rate Zones (1–5)", fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        zones.forEach { z ->
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Z${z.zone} • ${z.label}", fontSize = 12.sp)
                Text("${z.minBpm}-${z.maxBpm} bpm  •  ${z.pct}%", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = RawBeatColors.TextMuted)
            }
        }
    }
}

@Composable
private fun BreatheTab(liveBpm: Int?) {
    var running by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf("Ready") }
    var scaleTarget by remember { mutableFloatStateOf(0.7f) }
    val scale by animateFloatAsState(scaleTarget, animationSpec = tween(900), label = "orb")

    LaunchedEffect(running) {
        while (running) {
            phase = "Inhale"; scaleTarget = 1.0f; delay(4000)
            phase = "Exhale"; scaleTarget = 0.65f; delay(6000)
        }
        phase = "Ready"; scaleTarget = 0.72f
    }

    GlassCard(Modifier.fillMaxHeight(0.85f)) {
        Text("Guided HRV Coherence (4/6)", fontWeight = FontWeight.Bold)
        Text("Live HR: ${liveBpm ?: "--"} bpm", color = RawBeatColors.Cyan, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size((180 * scale).dp)) {
                drawCircle(color = RawBeatColors.Cyan.copy(alpha = 0.22f))
                drawCircle(color = RawBeatColors.Cyan, style = Stroke(4f))
            }
            Text(phase.uppercase(), fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = RawBeatColors.TextPrimary)
        }
        Button(onClick = { running = !running }, modifier = Modifier.fillMaxWidth()) {
            Text(if (running) "Stop Session" else "Start Breathe")
        }
    }
}

@Composable
private fun ColumnScope.DiagnosticsTab(
    state: TelemetryState,
    demoMode: Boolean,
    onToggleDemo: (Boolean) -> Unit,
    onExportCsv: () -> Unit,
    onExportDb: () -> Unit,
) {
    GlassCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Demo Mode (Synthetic Data)", fontWeight = FontWeight.Bold)
                Text("Preview UI without physical hardware", fontSize = 11.sp, color = RawBeatColors.TextMuted)
            }
            Switch(checked = demoMode, onCheckedChange = onToggleDemo)
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onExportCsv, modifier = Modifier.weight(1f)) { Text("Export CSV") }
            OutlinedButton(onClick = onExportDb, modifier = Modifier.weight(1f)) { Text("Export SQLite") }
        }
    }
    GlassCard(Modifier.weight(1f)) {
        Text("Recent 0xAA Packets (${state.crcValidCount}/${state.totalPackets} CRC OK)", fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(state.recentPackets) { pkt ->
                Column(Modifier.fillMaxWidth().background(Color(0xFF121824), RoundedCornerShape(8.dp)).padding(8.dp)) {
                    Text("${pkt.charShort} • ${pkt.typeHex} • ${pkt.length}B • ${if (pkt.crcValid) "CRC OK" else "FAIL"}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = if (pkt.crcValid) RawBeatColors.Recovery else RawBeatColors.Danger)
                    Text(pkt.hex, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = RawBeatColors.TextMuted, maxLines = 1)
                }
            }
        }
    }
}

private fun shareFile(ctx: android.content.Context, file: File, mime: String) {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(intent, "Share RawBeat Export"))
}
