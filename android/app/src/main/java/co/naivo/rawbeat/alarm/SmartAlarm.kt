package co.naivo.rawbeat.alarm

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import co.naivo.rawbeat.MainActivity
import co.naivo.rawbeat.data.PulseDatabase
import co.naivo.rawbeat.data.SmartAlarmConfig
import java.util.Calendar

object SmartAlarmScheduler {
    const val ACTION_FIRE = "co.naivo.rawbeat.ACTION_ALARM_FIRE"
    const val ACTION_DISMISS = "co.naivo.rawbeat.ACTION_ALARM_DISMISS"
    const val ACTION_SNOOZE = "co.naivo.rawbeat.ACTION_ALARM_SNOOZE"
    const val CHANNEL_ID = "rawbeat_smart_alarm"
    const val NOTIF_ID = 2002

    fun schedule(context: Context, cfg: SmartAlarmConfig) {
        val db = PulseDatabase(context)
        db.saveSmartAlarm(cfg)
        val mgr = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = alarmPendingIntent(context)
        if (!cfg.enabled) {
            mgr.cancel(pi)
            return
        }

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, cfg.hour)
            set(Calendar.MINUTE, cfg.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        val showIntent = PendingIntent.getActivity(
            context,
            200,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val info = AlarmManager.AlarmClockInfo(cal.timeInMillis, showIntent)
        try {
            mgr.setAlarmClock(info, pi)
        } catch (_: SecurityException) {
            mgr.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
        }
    }

    fun alarmPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            201,
            Intent(context, SmartAlarmReceiver::class.java).apply { action = ACTION_FIRE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

class SmartAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)

        when (intent.action) {
            SmartAlarmScheduler.ACTION_DISMISS -> {
                nm.cancel(SmartAlarmScheduler.NOTIF_ID)
                return
            }
            SmartAlarmScheduler.ACTION_SNOOZE -> {
                nm.cancel(SmartAlarmScheduler.NOTIF_ID)
                val mgr = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val snoozeMs = System.currentTimeMillis() + 9 * 60_000L
                val pi = SmartAlarmScheduler.alarmPendingIntent(context)
                runCatching { mgr.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, snoozeMs, pi) }
                return
            }
            SmartAlarmScheduler.ACTION_FIRE -> {
                val cfg = PulseDatabase(context).loadSmartAlarm()
                val fullScreenPi = PendingIntent.getActivity(
                    context,
                    202,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val dismissPi = PendingIntent.getBroadcast(
                    context,
                    203,
                    Intent(context, SmartAlarmReceiver::class.java).apply { action = SmartAlarmScheduler.ACTION_DISMISS },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val snoozePi = PendingIntent.getBroadcast(
                    context,
                    204,
                    Intent(context, SmartAlarmReceiver::class.java).apply { action = SmartAlarmScheduler.ACTION_SNOOZE },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val label = when (cfg.mode) {
                    "SLEEP_GOAL" -> "Sleep Goal (${cfg.goalPct}%) Reached"
                    "IN_THE_GREEN" -> "In the Green Wake Window"
                    else -> "Smart Alarm"
                }
                val builder = NotificationCompat.Builder(context, SmartAlarmScheduler.CHANNEL_ID)
                    .setContentTitle("RawBeat · $label")
                    .setContentText("Good morning — tap to view your overnight sleep & recovery.")
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setFullScreenIntent(fullScreenPi, true)
                    .setAutoCancel(true)
                    .addAction(0, "Snooze 9m", snoozePi)
                    .addAction(0, "Dismiss", dismissPi)

                if (cfg.bypassSilent) {
                    val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    runCatching {
                        val rt = RingtoneManager.getRingtone(context, soundUri)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            rt.audioAttributes = AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        }
                        rt.play()
                    }
                }
                runCatching {
                    val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    vib?.vibrate(VibrationEffect.createOneShot(700L, VibrationEffect.DEFAULT_AMPLITUDE))
                }
                nm.notify(SmartAlarmScheduler.NOTIF_ID, builder.build())
            }
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        val ch = NotificationChannel(
            SmartAlarmScheduler.CHANNEL_ID,
            "RawBeat Smart Alarm",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Exact wake alarms, sleep-goal windows, and snooze controls"
            enableVibration(true)
        }
        nm.createNotificationChannel(ch)
    }
}

class AlarmBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val cfg = PulseDatabase(context).loadSmartAlarm()
            if (cfg.enabled) SmartAlarmScheduler.schedule(context, cfg)
        }
    }
}
