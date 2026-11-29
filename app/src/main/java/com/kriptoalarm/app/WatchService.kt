package com.kriptoalarm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class WatchService : Service() {
    private var engine: Engine? = null
    private var wl: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val counter = AtomicInteger(0)

    companion object {
        const val CH_SVC = "service_v1"
        const val CH_ALERT = "alerts_v1"
        const val FG_ID = 7301
        const val ACTION_STOP = "com.kriptoalarm.app.STOP"

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, WatchService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Config.setRunning(applicationContext, false)
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
            return START_NOT_STICKY
        }
        Config.setRunning(applicationContext, true)
        val n = buildFg("Başlatılıyor…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(FG_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(FG_ID, n)
        }
        val e = engine
        if (e == null) {
            acquireLocks()
            engine = Engine(applicationContext, ::onAlert, ::onStatus).also { it.start() }
        } else {
            e.reloadConfig()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try { engine?.stop() } catch (_: Throwable) {}
        engine = null
        try { if (wl?.isHeld == true) wl?.release() } catch (_: Throwable) {}
        try { if (wifi?.isHeld == true) wifi?.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kriptoalarm:watch").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "kriptoalarm:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_SVC, "Takip servisi", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Yükseliş alarmları", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 300, 150, 300)
            }
        )
    }

    private fun openApp(): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildFg(text: String): Notification =
        NotificationCompat.Builder(this, CH_SVC)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Kripto Alarm çalışıyor")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp())
            .addAction(0, "Durdur", PendingIntent.getService(
                this, 1, Intent(this, WatchService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()

    private fun onStatus(text: String) {
        try {
            getSystemService(NotificationManager::class.java).notify(FG_ID, buildFg(text))
        } catch (_: Throwable) {
        }
    }

    private fun onAlert(sym: String, ex: String, change: Double, minutes: Double) {
        val mTxt = if (minutes % 1.0 == 0.0) minutes.toInt().toString() else minutes.toString()
        val txt = "🔴 MİDAS — $sym ($ex): son $mTxt dk'da +" + String.format(Locale.US, "%.2f", change) + "%"
        val time = SimpleDateFormat("HH:mm:ss", Locale("tr", "TR")).format(Date())
        Config.logAlert(applicationContext, "$time — $txt")
        // Her alarm ayrı bildirim; 40 slot döner (Android 50 aktif bildirimden fazlasını reddeder)
        val id = 20000 + (counter.getAndIncrement() % 40)
        val n = NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("🚀 Yükseliş")
            .setContentText(txt)
            .setStyle(NotificationCompat.BigTextStyle().bigText(txt))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(id, n)
        } catch (_: Throwable) {
        }
    }
}
