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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import co.naivo.rawbeat.alarm.SmartAlarmScheduler
import co.naivo.rawbeat.analytics.HrvCalculator
import co.naivo.rawbeat.ble.BleStateBus
import co.naivo.rawbeat.ble.RawBeatBleService
import co.naivo.rawbeat.ble.RawPacketItem
import co.naivo.rawbeat.ble.TelemetryState
import co.naivo.rawbeat.data.DailyMetricRow
import co.naivo.rawbeat.data.JournalEntryRow
import co.naivo.rawbeat.data.PulseDatabase
import co.naivo.rawbeat.data.SleepEpochRow
import co.naivo.rawbeat.data.SleepSessionSummary
import co.naivo.rawbeat.data.SmartAlarmConfig
import co.naivo.rawbeat.journal.JournalRepository
import co.naivo.rawbeat.metrics.MetricsEngine
import co.naivo.rawbeat.sleep.SleepStagingEngine
import co.naivo.rawbeat.ui.LocalRawBeatPalette
import co.naivo.rawbeat.ui.RawBeatTheme
import kotlinx.coroutines.delay
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.cos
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
            var darkMode by remember { mutableStateOf(true) }
            RawBeatTheme(darkMode = darkMode) {
                RawBeatApp(darkMode = darkMode, onToggleDarkMode = { darkMode = it })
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

private fun buildDemoSleepSessions(): List<SleepSessionSummary> {
    val now = System.currentTimeMillis()
    return (0..2).map { daysAgo ->
        val startMs = now - (daysAgo * 86_400_000L) - (8 * 3_600_000L)
        val totalEpochs = 460 - daysAgo * 18
        val epochs = List(totalEpochs) { i ->
            val phase = i % 92
            val stage = when {
                i < 10 || (i in 210..215) || (i in 360..364) -> "AWAKE"
                phase in 15..38 && i < 240 -> "DEEP_SWS"
                phase in 70..91 && i > 80 -> "REM"
                else -> "LIGHT"
            }
            val hr = when (stage) {
                "DEEP_SWS" -> 49 + (i % 4)
                "REM" -> 58 + (i % 7)
                "AWAKE" -> 66 + (i % 9)
                else -> 54 + (i % 5)
            }
            val hrv = when (stage) {
                "DEEP_SWS" -> 76.0 + (i % 8)
                "REM" -> 62.0 + (i % 9)
                "AWAKE" -> 38.0 + (i % 6)
                else -> 64.0 + (i % 7)
            }
            val motion = if (stage == "AWAKE") 0.24 else if (stage == "LIGHT") 0.05 else 0.02
            SleepEpochRow(startMs + i * 60_000L, stage, hr, hrv, motion)
        }
        val awake = epochs.count { it.stage == "AWAKE" }
        val light = epochs.count { it.stage == "LIGHT" }
        val deep = epochs.count { it.stage == "DEEP_SWS" }
        val rem = epochs.count { it.stage == "REM" }
        val tst = light + deep + rem
        SleepSessionSummary(
            id = (daysAgo + 1).toLong(),
            startMs = startMs,
            endMs = startMs + totalEpochs * 60_000L,
            timeInBedMin = totalEpochs,
            totalSleepMin = tst,
            efficiencyPct = (tst * 100.0 / totalEpochs).let { (it * 10).roundToInt() / 10.0 },
            restorativePct = ((deep + rem) * 100.0 / tst).let { (it * 10).roundToInt() / 10.0 },
            latencyMin = 10,
            wakeEvents = 3,
            performancePct = (tst * 100.0 / 480.0).coerceAtMost(100.0).let { (it * 10).roundToInt() / 10.0 },
            debtMin = (480 - tst).coerceAtLeast(0),
            consistencyPct = 88.0 - daysAgo * 3.0,
            awakeMin = awake,
            lightMin = light,
            deepMin = deep,
            remMin = rem,
            overnightRhr = 52 + daysAgo,
            lowestHr = 48 + daysAgo,
            avgHrvMs = 69.2 - daysAgo * 2.1,
            respRateBrpm = 14.1,
            skinTempDeltaC = -0.1 + daysAgo * 0.12,
            isNap = false,
            epochs = epochs,
        )
    }
}

private fun buildDemoDailyMetrics(): List<DailyMetricRow> {
    val today = LocalDate.now()
    return (13 downTo 0).map { d ->
        DailyMetricRow(
            dateIso = today.minusDays(d.toLong()).toString(),
            recoveryPct = (62 + ((d * 13) % 34)).coerceIn(35, 96),
            strainScore = (7.2 + ((d * 7) % 10) * 0.9).let { (it * 10).roundToInt() / 10.0 },
            estKcal = 2080 + ((d * 130) % 720),
            avgHrvMs = (54.0 + ((d * 9) % 24)).let { (it * 10).roundToInt() / 10.0 },
            rhrBpm = 52 + ((d * 3) % 6),
            respRateBrpm = 13.8 + (d % 3) * 0.2,
            skinTempDeltaC = (-0.2 + (d % 5) * 0.1).let { (it * 100).roundToInt() / 100.0 },
            stressAvg = (0.7 + (d % 4) * 0.35).let { (it * 10).roundToInt() / 10.0 },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RawBeatApp(darkMode: Boolean, onToggleDarkMode: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    val p = LocalRawBeatPalette.current
    val db = remember(ctx) { PulseDatabase(ctx) }
    val bleState by BleStateBus.state.collectAsState()

    var tab by remember { mutableIntStateOf(0) }
    var demoSleepPreview by remember { mutableStateOf(false) }
    var showFormulaSheet by remember { mutableStateOf(false) }
    var showProfileSheet by remember { mutableStateOf(false) }
    var experimentalBuzzEnabled by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableIntStateOf(0) }

    val profile = remember(refreshTick) { db.loadUserProfile() }
    var alarmConfig by remember { mutableStateOf(db.loadSmartAlarm()) }
    var journalToday by remember {
        mutableStateOf(
            db.getJournalEntries().find { it.entryDate == LocalDate.now().toString() }?.habits ?: emptySet()
        )
    }

    val storedSleep = remember(refreshTick, bleState.syncedCount) { db.getSleepSessions(14) }
    val storedDaily = remember(refreshTick, bleState.syncedCount) { db.getDailyMetrics(30) }
    val storedJournal = remember(refreshTick, journalToday) { db.getJournalEntries() }

    val activeState = remember(bleState, demoSleepPreview) {
        if (!demoSleepPreview) bleState
        else bleState.copy(
            demoMode = true,
            status = if (bleState.connected) bleState.status else "Preview Sleep Night Active",
            liveBpm = bleState.liveBpm ?: 61,
            batteryPct = bleState.batteryPct ?: 84,
            rmssdMs = bleState.rmssdMs ?: 69.2,
            sdnnMs = bleState.sdnnMs ?: 54.8,
            recentBpms = if (bleState.recentBpms.size >= 5) bleState.recentBpms else List(60) { i -> (62 + 12 * sin(i * 0.16)).roundToInt() },
        )
    }

    val sleepList = remember(storedSleep, demoSleepPreview) {
        if (demoSleepPreview) buildDemoSleepSessions() else storedSleep
    }
    val dailyList = remember(storedDaily, demoSleepPreview) {
        if (demoSleepPreview && storedDaily.isEmpty()) buildDemoDailyMetrics() else storedDaily
    }
    val baselines = remember(dailyList) { MetricsEngine.computeRollingBaselines(dailyList) }
    val sendAction: (String) -> Unit = { action ->
        val intent = Intent(ctx, RawBeatBleService::class.java).apply { this.action = action }
        ctx.startForegroundService(intent)
    }

    if (showFormulaSheet) {
        ModalBottomSheet(
            onDismissRequest = { showFormulaSheet = false },
            containerColor = p.card,
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                Text("Local Biometric Formulas", fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, color = p.textPrimary)
                Spacer(Modifier.height(8.dp))
                Text(SleepStagingEngine.FORMULA_DISCLOSURE, fontSize = 13.sp, color = p.textMuted, lineHeight = 19.sp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "HRV (rMSSD/SDNN) uses physiological RR artifact rejection (300–2000 ms, rejecting successive jumps >20% or >250 ms) and clamps spikes cleanly.",
                    fontSize = 12.sp,
                    color = p.textMuted,
                    lineHeight = 18.sp,
                )
                Spacer(Modifier.height(18.dp))
                Button(onClick = { showFormulaSheet = false }, modifier = Modifier.fillMaxWidth()) {
                    Text("Got it")
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showProfileSheet) {
        ProfileSettingsSheet(
            profile = profile,
            onDismiss = { showProfileSheet = false },
            onSave = { next ->
                db.saveUserProfile(next)
                refreshTick++
                showProfileSheet = false
            },
        )
    }

    Scaffold(
        containerColor = p.bg,
        bottomBar = {
            NavigationBar(containerColor = p.card) {
                listOf("Home", "Sleep", "Trends", "Breathe", "Diag").forEachIndexed { idx, label ->
                    val selected = tab == idx
                    val iconColor = if (selected) p.cyan else p.textMuted
                    NavigationBarItem(
                        selected = selected,
                        onClick = { tab = idx },
                        icon = { NavVectorIcon(idx = idx, color = iconColor) },
                        label = { Text(label, fontSize = 10.sp, maxLines = 1) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Top Status Header (Sync Now + Theme + Profile + Battery)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.rawbeat_logo),
                        contentDescription = "RawBeat logo",
                        modifier = Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)),
                    )
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text("RawBeat", color = p.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                            Text("v1.2", color = p.cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            activeState.status,
                            color = p.textMuted,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.cardBorder, CircleShape)
                            .clickable { onToggleDarkMode(!darkMode) }
                            .padding(horizontal = 7.dp, vertical = 5.dp),
                    ) {
                        Text(if (darkMode) "☀" else "☾", fontSize = 11.sp, color = p.textPrimary)
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(p.cardSubtle)
                            .border(1.dp, p.cardBorder, CircleShape)
                            .clickable { showProfileSheet = true }
                            .padding(horizontal = 7.dp, vertical = 5.dp),
                    ) {
                        Text("⚙", fontSize = 11.sp, color = p.textPrimary)
                    }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (activeState.isSyncing) p.amber.copy(alpha = 0.2f) else p.cardSubtle)
                            .border(1.dp, if (activeState.isSyncing) p.amber else p.cardBorder, CircleShape)
                            .clickable { sendAction(RawBeatBleService.ACTION_HISTORY_SYNC) }
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        Text(
                            if (activeState.isSyncing) "Syncing…" else "Sync Now",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (activeState.isSyncing) p.amber else p.textPrimary,
                        )
                    }
                    Text(
                        "${activeState.batteryPct ?: "--"}%",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.recovery,
                        modifier = Modifier
                            .background(p.cardSubtle, CircleShape)
                            .border(1.dp, p.cardBorder, CircleShape)
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                    )
                }
            }

            when (tab) {
                0 -> HomeTab(
                    state = activeState,
                    sleep = sleepList.firstOrNull(),
                    baselines = baselines,
                    profile = profile,
                    journalToday = journalToday,
                    onToggleHabit = { habitId ->
                        val next = if (journalToday.contains(habitId)) journalToday - habitId else journalToday + habitId
                        journalToday = next
                        db.saveJournalEntry(LocalDate.now().toString(), next, "")
                        refreshTick++
                    },
                    onShowFormula = { showFormulaSheet = true },
                    sendAction = sendAction,
                )
                1 -> SleepTab(
                    sessions = sleepList,
                    alarmConfig = alarmConfig,
                    sleepNeedMin = profile.sleepNeedMin,
                    isPreview = demoSleepPreview,
                    onUpdateAlarm = { next ->
                        alarmConfig = next
                        SmartAlarmScheduler.schedule(ctx, next)
                    },
                )
                2 -> TrendsJournalTab(
                    daily = dailyList,
                    journal = if (demoSleepPreview && storedJournal.isEmpty()) {
                        listOf(
                            JournalEntryRow(LocalDate.now().minusDays(2).toString(), setOf("caffeine", "screen_late"), "", ""),
                            JournalEntryRow(LocalDate.now().minusDays(4).toString(), setOf("magnesium", "hard_workout"), "", ""),
                        )
                    } else storedJournal,
                    baselines = baselines,
                    recentBpms = activeState.recentBpms,
                    profile = profile,
                )
                3 -> BreatheTab(activeState.liveBpm)
                else -> DiagnosticsTab(
                    state = activeState,
                    demoSleepPreview = demoSleepPreview,
                    darkMode = darkMode,
                    experimentalBuzzEnabled = experimentalBuzzEnabled,
                    onToggleDemoSleep = { demoSleepPreview = it },
                    onToggleDarkMode = onToggleDarkMode,
                    onToggleExperimentalBuzz = { experimentalBuzzEnabled = it },
                    onOpenProfile = { showProfileSheet = true },
                    onTestBuzz = { sendAction(RawBeatBleService.ACTION_TEST_BUZZ) },
                    onExportCsv = { shareFile(ctx, db.exportHrCsv(ctx), "text/csv") },
                    onExportDb = { shareFile(ctx, db.exportDatabaseCopy(ctx), "application/octet-stream") },
                )
            }
        }
    }
}

@Composable
private fun GlassCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val p = LocalRawBeatPalette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(p.card, RoundedCornerShape(18.dp))
            .border(1.dp, p.cardBorder, RoundedCornerShape(18.dp))
            .padding(14.dp),
        content = content,
    )
}

@Composable
private fun NavVectorIcon(idx: Int, color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val sw = 2.dp.toPx()
        when (idx) {
            0 -> { // Home
                val path = Path().apply {
                    moveTo(w * 0.14f, h * 0.48f)
                    lineTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.86f, h * 0.48f)
                    lineTo(w * 0.78f, h * 0.48f)
                    lineTo(w * 0.78f, h * 0.86f)
                    lineTo(w * 0.22f, h * 0.86f)
                    lineTo(w * 0.22f, h * 0.48f)
                    close()
                }
                drawPath(path, color = color, style = Stroke(sw, cap = StrokeCap.Round))
            }
            1 -> { // Sleep (crescent moon)
                drawArc(
                    color = color,
                    startAngle = 35f,
                    sweepAngle = 250f,
                    useCenter = false,
                    topLeft = Offset(w * 0.18f, h * 0.18f),
                    size = Size(w * 0.64f, h * 0.64f),
                    style = Stroke(sw, cap = StrokeCap.Round),
                )
                drawArc(
                    color = color,
                    startAngle = 115f,
                    sweepAngle = 120f,
                    useCenter = false,
                    topLeft = Offset(w * 0.34f, h * 0.16f),
                    size = Size(w * 0.50f, h * 0.50f),
                    style = Stroke(sw * 0.85f, cap = StrokeCap.Round),
                )
            }
            2 -> { // Trends (line chart)
                val path = Path().apply {
                    moveTo(w * 0.12f, h * 0.78f)
                    lineTo(w * 0.36f, h * 0.52f)
                    lineTo(w * 0.58f, h * 0.64f)
                    lineTo(w * 0.88f, h * 0.22f)
                }
                drawPath(path, color = color, style = Stroke(sw, cap = StrokeCap.Round))
                drawLine(color.copy(alpha = 0.5f), Offset(w * 0.12f, h * 0.86f), Offset(w * 0.88f, h * 0.86f), strokeWidth = 1.4.dp.toPx())
            }
            3 -> { // Breathe (concentric orb)
                drawCircle(color = color.copy(alpha = 0.45f), radius = w * 0.36f, style = Stroke(sw * 0.85f))
                drawCircle(color = color, radius = w * 0.16f)
            }
            else -> { // Diag (pulse wave)
                val path = Path().apply {
                    moveTo(w * 0.08f, h * 0.52f)
                    lineTo(w * 0.30f, h * 0.52f)
                    lineTo(w * 0.42f, h * 0.22f)
                    lineTo(w * 0.56f, h * 0.80f)
                    lineTo(w * 0.68f, h * 0.42f)
                    lineTo(w * 0.78f, h * 0.52f)
                    lineTo(w * 0.92f, h * 0.52f)
                }
                drawPath(path, color = color, style = Stroke(sw, cap = StrokeCap.Round))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileSettingsSheet(
    profile: co.naivo.rawbeat.data.UserProfile,
    onDismiss: () -> Unit,
    onSave: (co.naivo.rawbeat.data.UserProfile) -> Unit,
) {
    val p = LocalRawBeatPalette.current
    var ageText by remember { mutableStateOf(profile.age.toString()) }
    var weightText by remember { mutableStateOf(profile.weightKg.toString()) }
    var sex by remember { mutableStateOf(profile.sex) }
    var rhrText by remember { mutableStateOf(profile.restingHr.toString()) }
    var maxHrText by remember { mutableStateOf(profile.maxHr.toString()) }
    var sleepHoursText by remember { mutableStateOf("%.1f".format(profile.sleepNeedMin / 60.0)) }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = p.card) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Profile Settings", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = p.textPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = ageText, onValueChange = { ageText = it }, label = { Text("Age") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(value = weightText, onValueChange = { weightText = it }, label = { Text("Weight kg") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = sex.equals("male", true), onClick = { sex = "male" }, label = { Text("Male") })
                FilterChip(selected = sex.equals("female", true), onClick = { sex = "female" }, label = { Text("Female") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = rhrText, onValueChange = { rhrText = it }, label = { Text("Resting HR") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(value = maxHrText, onValueChange = { maxHrText = it }, label = { Text("Max HR") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(value = sleepHoursText, onValueChange = { sleepHoursText = it }, label = { Text("Sleep h") }, modifier = Modifier.weight(1f), singleLine = true)
            }
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = {
                    val age = ageText.toIntOrNull()?.coerceIn(12, 100) ?: profile.age
                    val wt = weightText.toDoubleOrNull()?.coerceIn(30.0, 220.0) ?: profile.weightKg
                    val rhr = rhrText.toIntOrNull()?.coerceIn(30, 120) ?: profile.restingHr
                    val mhr = maxHrText.toIntOrNull()?.coerceIn(120, 230) ?: profile.maxHr
                    val sh = sleepHoursText.toDoubleOrNull()?.coerceIn(4.0, 12.0) ?: (profile.sleepNeedMin / 60.0)
                    onSave(co.naivo.rawbeat.data.UserProfile(age, wt, sex, rhr, mhr, (sh * 60.0).roundToInt()))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save & Recalculate Live")
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}

@Composable
private fun HrZonesBar(bpms: List<Int>, profile: co.naivo.rawbeat.data.UserProfile) {
    val p = LocalRawBeatPalette.current
    val (_, zones) = remember(bpms, profile) {
        HrvCalculator.computeZonesAndStrain(bpms, maxHr = profile.maxHr, rhr = profile.restingHr)
    }
    val zoneColors = listOf(Color(0xFF64748B), Color(0xFF38BDF8), Color(0xFF10D97D), Color(0xFFF5A623), Color(0xFFFF3B5C))
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text("HR ZONES (Z1–Z5)", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
        Row(Modifier.fillMaxWidth().height(12.dp).clip(CircleShape).background(p.cardSubtle)) {
            zones.forEachIndexed { idx, z ->
                val frac = (z.pct / 100.0).toFloat()
                if (frac > 0.001f) {
                    Box(Modifier.weight(frac).fillMaxHeight().background(zoneColors[idx]))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            zones.forEachIndexed { idx, z ->
                val mins = (z.seconds / 60.0)
                Text(
                    "Z${z.zone} %.1fm".format(mins),
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    color = zoneColors[idx],
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun SubtleInfoButton(onClick: () -> Unit) {
    val p = LocalRawBeatPalette.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(22.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
    ) {
        Text("ⓘ", color = p.textMuted.copy(alpha = 0.65f), fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun StressNeedleGauge(score: Double) {
    val p = LocalRawBeatPalette.current
    val clamped = score.coerceIn(0.0, 3.0)
    val anim by animateFloatAsState((clamped / 3.0).toFloat(), tween(600), label = "stress")
    val color = when {
        clamped < 1.0 -> p.recovery
        clamped < 2.0 -> p.amber
        else -> p.danger
    }
    val statusLabel = when {
        clamped < 1.0 -> "Restorative"
        clamped < 2.0 -> "Moderate"
        else -> "High"
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Canvas(Modifier.fillMaxWidth().height(122.dp)) {
            val arcW = (size.width * 0.66f).coerceAtMost(210.dp.toPx())
            val left = (size.width - arcW) / 2f
            val top = 12.dp.toPx()
            val arcSize = Size(arcW, arcW)
            val stroke = 11.dp.toPx()
            drawArc(p.recovery, 180f, 60f, false, Offset(left, top), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            drawArc(p.amber, 240f, 60f, false, Offset(left, top), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
            drawArc(p.danger, 300f, 60f, false, Offset(left, top), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))

            val cx = size.width / 2f
            val cy = top + arcW / 2f
            val angleRad = (180f + anim * 180f) * (PI / 180.0)
            val r = arcW / 2f - stroke - 2.dp.toPx()
            val nx = cx + (cos(angleRad) * r).toFloat()
            val ny = cy + (sin(angleRad) * r).toFloat()
            drawLine(p.textPrimary, Offset(cx, cy), Offset(nx, ny), strokeWidth = 3.5.dp.toPx(), cap = StrokeCap.Round)
            drawCircle(color, radius = 5.5.dp.toPx(), center = Offset(cx, cy))
        }
        Spacer(Modifier.height(2.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Text("0.0", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = p.recovery, modifier = Modifier.padding(top = 4.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("%.1f / 3.0".format(clamped), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp, color = color)
                Text(statusLabel, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = color)
            }
            Text("3.0", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = p.danger, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun AnimatedMetricRing(label: String, value: String, progress: Float, color: Color) {
    val p = LocalRawBeatPalette.current
    val animProgress by animateFloatAsState(progress.coerceIn(0f, 1f), animationSpec = tween(700), label = label)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(94.dp)) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = 9.5.dp.toPx()
                drawArc(
                    color = p.cardBorder,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = animProgress * 360f,
                    useCenter = false,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }
            Text(value, color = p.textPrimary, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
        }
        Spacer(Modifier.height(5.dp))
        Text(label, color = p.textMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeTab(
    state: TelemetryState,
    sleep: SleepSessionSummary?,
    baselines: co.naivo.rawbeat.metrics.RollingBaselines,
    profile: co.naivo.rawbeat.data.UserProfile,
    journalToday: Set<String>,
    onToggleHabit: (String) -> Unit,
    onShowFormula: () -> Unit,
    sendAction: (String) -> Unit,
) {
    val p = LocalRawBeatPalette.current
    val strain = MetricsEngine.computeStrain(state.recentBpms, profile)
    val kcal = MetricsEngine.estimateEnergyBurnKcal(state.recentBpms, profile)
    val recovery = MetricsEngine.computeRecoveryPct(state.rmssdMs ?: sleep?.avgHrvMs, sleep?.overnightRhr ?: state.liveBpm, sleep?.performancePct, baselines)
    val stress = MetricsEngine.computeStressScore(state.rmssdMs, baselines.avgHrvMs)
    val scroll = rememberScrollState()

    Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!baselines.isCalibrated) {
            GlassCard {
                Text(
                    "Calibrating 7-day baseline (Day ${baselines.daysAvailable.coerceAtLeast(1)}/7)",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.amber,
                )
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { (baselines.daysAvailable / 7f).coerceIn(0.14f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                    color = p.amber,
                    trackColor = p.cardSubtle,
                )
            }
        }

        // Animated Hero Ring Trio (single subtle ⓘ icon only)
        GlassCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("TODAY'S READINESS", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
                SubtleInfoButton(onClick = onShowFormula)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                AnimatedMetricRing("Recovery", "$recovery%", recovery / 100f, if (recovery >= 67) p.recovery else if (recovery >= 34) p.amber else p.danger)
                AnimatedMetricRing("Strain", "%.1f".format(strain), (strain / 21.0).toFloat(), p.strain)
                AnimatedMetricRing("Sleep", sleep?.let { "${it.performancePct.roundToInt()}%" } ?: "--", ((sleep?.performancePct ?: 0.0) / 100.0).toFloat(), p.sleep)
            }
        }

        // Live HR + Sparkline + HR Zones Card (Clean Connect / Stop toggle, no duplicate Sync button)
        GlassCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("LIVE HEART RATE", color = p.textMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(state.liveBpm?.toString() ?: "--", color = p.cyan, fontSize = 40.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold)
                        Text("BPM", color = p.textMuted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                    }
                }
                Canvas(Modifier.width(155.dp).height(52.dp)) {
                    val pts = state.recentBpms
                    if (pts.size >= 2) {
                        val minV = pts.minOrNull()!!.toFloat() - 3f
                        val maxV = pts.maxOrNull()!!.toFloat() + 3f
                        val path = Path()
                        pts.forEachIndexed { idx, v ->
                            val x = idx.toFloat() / (pts.size - 1) * size.width
                            val y = size.height - ((v - minV) / (maxV - minV).coerceAtLeast(1f)) * size.height
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, color = p.cyan, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
            }
            Text(
                "Synced: ${state.syncedCount} rows  •  CRC: ${if (state.totalPackets > 0) "${state.crcValidCount * 100 / state.totalPackets}%" else "--"}  •  ${if (state.rrLocked) "RR Locked" else "Awaiting RR"}",
                color = p.textMuted,
                fontSize = 11.sp,
            )
            Spacer(Modifier.height(8.dp))
            HrZonesBar(bpms = state.recentBpms, profile = profile)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!state.connected) {
                    Button(onClick = { sendAction(RawBeatBleService.ACTION_CONNECT) }, modifier = Modifier.fillMaxWidth()) { Text("Connect Strap") }
                } else {
                    Button(
                        onClick = { sendAction(if (state.recording) RawBeatBleService.ACTION_RECORD_OFF else RawBeatBleService.ACTION_RECORD_ON) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = if (state.recording) p.danger else p.cyan),
                    ) { Text(if (state.recording) "Stop Recording" else "Start Live Recording") }
                }
            }
        }

        // Stress Gauge (0–3 with non-overlapping labels)
        GlassCard {
            Text("STRESS / AROUSAL MONITOR", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
            StressNeedleGauge(stress)
        }

        // Today's Vitals Grid (single source of truth for Strain)
        GlassCard {
            Text("TODAY'S VITALS VS 7D BASELINE", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VitalTile(Modifier.weight(1f), "HRV (rMSSD)", state.rmssdMs?.let { "%.0f ms".format(it) } ?: "--", "Base %.0f".format(baselines.avgHrvMs), p.recovery)
                VitalTile(Modifier.weight(1f), "RHR", "${sleep?.overnightRhr ?: profile.restingHr} bpm", "Base %.0f".format(baselines.avgRhrBpm), p.cyan)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VitalTile(Modifier.weight(1f), "Resp Rate", "%.1f".format(sleep?.respRateBrpm ?: baselines.avgRespRate), "br/min", p.sleep)
                VitalTile(Modifier.weight(1f), "Est Energy", "$kcal kcal", "Strain %.1f".format(strain), p.amber)
                VitalTile(Modifier.weight(1f), "Skin Temp Δ", "%+.2f°C".format(sleep?.skinTempDeltaC ?: baselines.avgSkinTempDeltaC), "vs base", p.strain)
            }
        }

        // Wrapping Habit Journal FlowRow (zero clipping)
        GlassCard {
            Text("QUICK NIGHTLY JOURNAL", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                JournalRepository.NIGHTLY_HABITS.forEach { h ->
                    val active = journalToday.contains(h.id)
                    FilterChip(
                        selected = active,
                        onClick = { onToggleHabit(h.id) },
                        label = { Text("${h.emoji} ${h.label}", fontSize = 11.sp, maxLines = 1) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = p.cyan.copy(alpha = 0.2f),
                            selectedLabelColor = p.cyan,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun VitalTile(modifier: Modifier, label: String, value: String, sub: String, accent: Color) {
    val p = LocalRawBeatPalette.current
    Column(
        modifier = modifier
            .background(p.cardSubtle, RoundedCornerShape(12.dp))
            .border(1.dp, p.cardBorder, RoundedCornerShape(12.dp))
            .padding(10.dp),
    ) {
        Text(label, fontSize = 10.sp, color = p.textMuted, maxLines = 1)
        Text(value, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, fontFamily = FontFamily.Monospace, color = accent)
        Text(sub, fontSize = 9.sp, color = p.textMuted)
    }
}

@Composable
private fun SleepTab(
    sessions: List<SleepSessionSummary>,
    alarmConfig: SmartAlarmConfig,
    sleepNeedMin: Int,
    isPreview: Boolean,
    onUpdateAlarm: (SmartAlarmConfig) -> Unit,
) {
    val p = LocalRawBeatPalette.current
    var selectedIdx by remember(sessions.size) { mutableIntStateOf(0) }
    var scrubIdx by remember(selectedIdx) { mutableStateOf<Int?>(null) }
    val session = sessions.getOrNull(selectedIdx)
    val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()) }
    val (bedH, bedM) = SleepStagingEngine.estimateBedtime(alarmConfig.hour, alarmConfig.minute, sleepNeedMin)
    fun fmtHm(mins: Int) = "${mins / 60}h ${mins % 60}m"

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (isPreview) {
            GlassCard {
                Text(
                    "Preview Sleep Night Active (synthetic data — turn off in Diag before real sync)",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = p.amber,
                )
            }
        }

        // Past Nights selector
        if (sessions.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                sessions.forEachIndexed { i, s ->
                    val label = LocalDate.ofInstant(Instant.ofEpochMilli(s.endMs), ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d"))
                    FilterChip(
                        selected = i == selectedIdx,
                        onClick = { selectedIdx = i },
                        label = { Text(if (s.isNap) "$label (Nap)" else label, fontSize = 11.sp) },
                    )
                }
            }
        }

        GlassCard {
            Text("4-STAGE HYPNOGRAM", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
            Spacer(Modifier.height(6.dp))
            if (session == null || session.epochs.isEmpty()) {
                Text("Wear your strap overnight or tap Sync Now to drain stored 0x2F sleep data.", fontSize = 12.sp, color = p.textMuted)
            } else {
                val scrubbed = scrubIdx?.let { session.epochs.getOrNull(it.coerceIn(0, session.epochs.lastIndex)) }
                if (scrubbed != null) {
                    Text(
                        "${timeFmt.format(Instant.ofEpochMilli(scrubbed.epochTsMs))}  •  ${scrubbed.stage}  •  ${scrubbed.hrBpm} bpm  •  ${"%.0f".format(scrubbed.hrvMs)} ms HRV",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.cyan,
                    )
                } else {
                    Text("Tap chart to scrub exact time & sleep stage", fontSize = 10.sp, color = p.textMuted)
                }
                Spacer(Modifier.height(6.dp))
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(124.dp)
                        .pointerInput(session.epochs.size) {
                            detectTapGestures { offset ->
                                val idx = ((offset.x / size.width) * session.epochs.size).toInt().coerceIn(0, session.epochs.lastIndex)
                                scrubIdx = idx
                            }
                        }
                ) {
                    val stepW = size.width / session.epochs.size.coerceAtLeast(1)
                    session.epochs.forEachIndexed { idx, ep ->
                        val (row, col) = when (ep.stage) {
                            "AWAKE" -> 0 to p.stageAwake
                            "REM" -> 1 to p.stageRem
                            "LIGHT" -> 2 to p.stageLight
                            else -> 3 to p.stageDeep
                        }
                        val y = row * (size.height / 4f)
                        drawRoundRect(
                            color = col,
                            topLeft = Offset(idx * stepW, y + 3f),
                            size = Size((stepW + 0.6f), size.height / 4f - 6f),
                            cornerRadius = CornerRadius(2f, 2f),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                // Stacked stage breakdown bar
                val total = session.timeInBedMin.coerceAtLeast(1).toFloat()
                Row(Modifier.fillMaxWidth().height(16.dp).clip(CircleShape)) {
                    Box(Modifier.weight((session.awakeMin / total).coerceAtLeast(0.01f)).fillMaxHeight().background(p.stageAwake))
                    Box(Modifier.weight((session.lightMin / total).coerceAtLeast(0.01f)).fillMaxHeight().background(p.stageLight))
                    Box(Modifier.weight((session.deepMin / total).coerceAtLeast(0.01f)).fillMaxHeight().background(p.stageDeep))
                    Box(Modifier.weight((session.remMin / total).coerceAtLeast(0.01f)).fillMaxHeight().background(p.stageRem))
                }
                Spacer(Modifier.height(8.dp))
                // Exact Xh Ym and % per stage
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VitalTile(Modifier.weight(1f), "Awake", fmtHm(session.awakeMin), "${(session.awakeMin * 100 / total).roundToInt()}%", p.stageAwake)
                    VitalTile(Modifier.weight(1f), "Light", fmtHm(session.lightMin), "${(session.lightMin * 100 / total).roundToInt()}%", p.stageLight)
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VitalTile(Modifier.weight(1f), "Deep/SWS", fmtHm(session.deepMin), "${(session.deepMin * 100 / total).roundToInt()}%", p.stageDeep)
                    VitalTile(Modifier.weight(1f), "REM", fmtHm(session.remMin), "${(session.remMin * 100 / total).roundToInt()}%", p.stageRem)
                }
            }
        }

        if (session != null) {
            GlassCard {
                Text("SLEEP METRICS", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VitalTile(Modifier.weight(1f), "Total Sleep", fmtHm(session.totalSleepMin), "Perf ${session.performancePct.roundToInt()}%", p.sleep)
                    VitalTile(Modifier.weight(1f), "Time in Bed", fmtHm(session.timeInBedMin), "Latency ${session.latencyMin}m", p.cyan)
                    VitalTile(Modifier.weight(1f), "Efficiency", "${session.efficiencyPct}%", "Wakes ${session.wakeEvents}", p.recovery)
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VitalTile(Modifier.weight(1f), "Restorative", "${session.restorativePct}%", "Deep + REM", p.stageRem)
                    VitalTile(Modifier.weight(1f), "Overnight RHR", "${session.overnightRhr} bpm", "Low ${session.lowestHr}", p.cyan)
                    VitalTile(Modifier.weight(1f), "Avg HRV", "%.0f ms".format(session.avgHrvMs), "Resp %.1f".format(session.respRateBrpm), p.recovery)
                }
                Spacer(Modifier.height(10.dp))
                // Overnight HR + HRV dual chart
                Text("OVERNIGHT HR (CYAN) & HRV (GREEN)", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
                Spacer(Modifier.height(4.dp))
                Canvas(Modifier.fillMaxWidth().height(92.dp)) {
                    val eps = session.epochs
                    if (eps.size >= 2) {
                        val hrMin = eps.minOf { it.hrBpm }.toFloat() - 3f
                        val hrMax = eps.maxOf { it.hrBpm }.toFloat() + 3f
                        val hrvMin = eps.minOf { it.hrvMs }.toFloat() - 5f
                        val hrvMax = eps.maxOf { it.hrvMs }.toFloat() + 5f
                        val hrPath = Path()
                        val hrvPath = Path()
                        eps.forEachIndexed { idx, ep ->
                            val x = idx.toFloat() / (eps.size - 1) * size.width
                            val yHr = size.height - ((ep.hrBpm - hrMin) / (hrMax - hrMin).coerceAtLeast(1f)) * size.height
                            val yHrv = size.height - ((ep.hrvMs.toFloat() - hrvMin) / (hrvMax - hrvMin).coerceAtLeast(1f)) * size.height
                            if (idx == 0) {
                                hrPath.moveTo(x, yHr)
                                hrvPath.moveTo(x, yHrv)
                            } else {
                                hrPath.lineTo(x, yHr)
                                hrvPath.lineTo(x, yHrv)
                            }
                        }
                        drawPath(hrPath, p.cyan, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
                        drawPath(hrvPath, p.recovery, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
            }
        }

        // Sleep Planner & Local Smart Alarm
        GlassCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("SLEEP PLANNER & SMART ALARM", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
                    Text(
                        "Go to bed by %02d:%02d for %dh %02dm".format(bedH, bedM, sleepNeedMin / 60, sleepNeedMin % 60),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = p.sleep,
                    )
                }
                Switch(
                    checked = alarmConfig.enabled,
                    onCheckedChange = { onUpdateAlarm(alarmConfig.copy(enabled = it)) },
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("EXACT" to "Exact", "SLEEP_GOAL" to "Goal ${alarmConfig.goalPct}%", "IN_THE_GREEN" to "Green ≥67%").forEach { (id, label) ->
                    FilterChip(
                        selected = alarmConfig.mode == id,
                        onClick = { onUpdateAlarm(alarmConfig.copy(mode = id)) },
                        label = { Text(label, fontSize = 10.sp) },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Wake target: %02d:%02d (1h window)".format(alarmConfig.hour, alarmConfig.minute), fontSize = 12.sp, color = p.textPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { onUpdateAlarm(alarmConfig.copy(hour = (alarmConfig.hour + 23) % 24)) }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("-1h") }
                    OutlinedButton(onClick = { onUpdateAlarm(alarmConfig.copy(hour = (alarmConfig.hour + 1) % 24)) }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("+1h") }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Bypass silent mode audio", fontSize = 12.sp, color = p.textMuted)
                Switch(checked = alarmConfig.bypassSilent, onCheckedChange = { onUpdateAlarm(alarmConfig.copy(bypassSilent = it)) })
            }
        }
    }
}

@Composable
private fun TrendsJournalTab(
    daily: List<DailyMetricRow>,
    journal: List<JournalEntryRow>,
    baselines: co.naivo.rawbeat.metrics.RollingBaselines,
    recentBpms: List<Int>,
    profile: co.naivo.rawbeat.data.UserProfile,
) {
    val p = LocalRawBeatPalette.current
    var rangeDays by remember { mutableIntStateOf(7) }
    val slice = remember(daily, rangeDays) { daily.takeLast(rangeDays) }
    val correlations = remember(journal, daily) { JournalRepository.computeCorrelations(journal, daily) }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GlassCard {
            HrZonesBar(bpms = recentBpms, profile = profile)
        }
        GlassCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("TRENDS ($rangeDays DAYS)", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = rangeDays == 7, onClick = { rangeDays = 7 }, label = { Text("7d") })
                    FilterChip(selected = rangeDays == 30, onClick = { rangeDays = 30 }, label = { Text("30d") })
                }
            }
            Spacer(Modifier.height(6.dp))
            if (!baselines.isCalibrated) {
                Text("Calibrating 7-day baseline (Day ${baselines.daysAvailable.coerceAtLeast(1)}/7)", color = p.amber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
            TrendMiniChart("HRV (rMSSD ms)", slice.map { it.avgHrvMs.toFloat() }, p.recovery)
            Spacer(Modifier.height(8.dp))
            TrendMiniChart("Resting HR (bpm)", slice.map { it.rhrBpm.toFloat() }, p.cyan)
            Spacer(Modifier.height(8.dp))
            TrendMiniChart("Strain (0–21)", slice.map { it.strainScore.toFloat() }, p.strain)
        }

        GlassCard {
            Text("HABIT VS NEXT-MORNING HRV CORRELATIONS", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = p.textMuted)
            Spacer(Modifier.height(6.dp))
            if (correlations.isEmpty()) {
                Text("Toggle nightly habits on the Home tab to see automatic HRV & RHR impact deltas here.", fontSize = 12.sp, color = p.textMuted)
            } else {
                correlations.forEach { c ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .background(p.cardSubtle, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${c.emoji} ${c.label} (${c.count}x)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
                        Text(
                            "%+.1f%% HRV  •  %+.1f RHR".format(c.hrvDeltaPct, c.rhrDeltaBpm),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (c.hrvDeltaPct >= 0) p.recovery else p.amber,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrendMiniChart(title: String, values: List<Float>, color: Color) {
    val p = LocalRawBeatPalette.current
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary)
            Text(values.lastOrNull()?.let { "%.1f".format(it) } ?: "--", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = color)
        }
        Spacer(Modifier.height(4.dp))
        Canvas(Modifier.fillMaxWidth().height(54.dp).background(p.cardSubtle, RoundedCornerShape(10.dp))) {
            if (values.size >= 2) {
                val minV = values.minOrNull()!! - 2f
                val maxV = values.maxOrNull()!! + 2f
                val path = Path()
                values.forEachIndexed { idx, v ->
                    val x = 10f + idx.toFloat() / (values.size - 1) * (size.width - 20f)
                    val y = size.height - 8f - ((v - minV) / (maxV - minV).coerceAtLeast(1f)) * (size.height - 16f)
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, Brush.horizontalGradient(listOf(color.copy(alpha = 0.6f), color)), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
            }
        }
    }
}

@Composable
private fun BreatheTab(liveBpm: Int?) {
    val p = LocalRawBeatPalette.current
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

    GlassCard(Modifier.fillMaxHeight(0.88f)) {
        Text("Guided HRV Coherence (4/6)", fontWeight = FontWeight.Bold, color = p.textPrimary)
        Text("Live HR: ${liveBpm ?: "--"} bpm", color = p.cyan, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size((190 * scale).dp)) {
                drawCircle(color = p.cyan.copy(alpha = 0.22f))
                drawCircle(color = p.cyan, style = Stroke(4.dp.toPx()))
            }
            Text(phase.uppercase(), fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = p.textPrimary)
        }
        Button(onClick = { running = !running }, modifier = Modifier.fillMaxWidth()) {
            Text(if (running) "Stop Session" else "Start Breathe")
        }
    }
}

@Composable
private fun ColumnScope.DiagnosticsTab(
    state: TelemetryState,
    demoSleepPreview: Boolean,
    darkMode: Boolean,
    experimentalBuzzEnabled: Boolean,
    onToggleDemoSleep: (Boolean) -> Unit,
    onToggleDarkMode: (Boolean) -> Unit,
    onToggleExperimentalBuzz: (Boolean) -> Unit,
    onOpenProfile: () -> Unit,
    onTestBuzz: () -> Unit,
    onExportCsv: () -> Unit,
    onExportDb: () -> Unit,
) {
    val p = LocalRawBeatPalette.current
    GlassCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Dark Mode (Obsidian)", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = p.textPrimary)
                Text("Switch between Dark & Daylight themes", fontSize = 10.sp, color = p.textMuted)
            }
            Switch(checked = darkMode, onCheckedChange = onToggleDarkMode)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Demo / Preview Sleep Night", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = p.textPrimary)
                Text("Preview data only (off by default) • inspect Sleep Breakdown", fontSize = 10.sp, color = p.textMuted)
            }
            Switch(checked = demoSleepPreview, onCheckedChange = onToggleDemoSleep)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Test Strap Buzz (Experimental)", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = p.amber)
                Text("Disabled by default • sends 0x4F test pulse", fontSize = 10.sp, color = p.textMuted)
            }
            Switch(checked = experimentalBuzzEnabled, onCheckedChange = onToggleExperimentalBuzz)
        }
        if (experimentalBuzzEnabled) {
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onTestBuzz, modifier = Modifier.fillMaxWidth()) {
                Text("Send Experimental Buzz Pulse")
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("RTC: ${state.rtcStatus}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = p.cyan)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onOpenProfile, modifier = Modifier.weight(1f)) { Text("Profile") }
            Button(onClick = onExportCsv, modifier = Modifier.weight(1f)) { Text("CSV") }
            OutlinedButton(onClick = onExportDb, modifier = Modifier.weight(1f)) { Text("SQLite") }
        }
    }

    if (state.syncLog.isNotEmpty()) {
        GlassCard {
            Text("0x2F Sync Log", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = p.textPrimary)
            Spacer(Modifier.height(4.dp))
            state.syncLog.take(6).forEach { line ->
                Text(line, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = p.textMuted)
            }
        }
    }

    GlassCard(Modifier.weight(1f)) {
        Text("Recent 0xAA Packets (${state.crcValidCount}/${state.totalPackets} CRC OK)", fontWeight = FontWeight.Bold, fontSize = 12.sp, color = p.textPrimary)
        Spacer(Modifier.height(6.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(state.recentPackets) { pkt ->
                Column(Modifier.fillMaxWidth().background(p.cardSubtle, RoundedCornerShape(8.dp)).padding(8.dp)) {
                    Text("${pkt.charShort} • ${pkt.typeHex} • ${pkt.length}B • ${if (pkt.crcValid) "CRC OK" else "FAIL"}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = if (pkt.crcValid) p.recovery else p.danger)
                    Text(pkt.hex, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = p.textMuted, maxLines = 1)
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
