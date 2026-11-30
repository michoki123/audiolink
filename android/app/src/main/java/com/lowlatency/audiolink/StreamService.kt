package com.lowlatency.audiolink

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

class StreamService : Service() {

    companion object {
        const val ACTION_STOP = "com.lowlatency.audiolink.STOP"
        @Volatile var running = false
        @Volatile var status = "Detenido"
    }

    private var engine: Engine? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        val host = intent?.getStringExtra("host")
        if (host == null) {
            shutdown()
            return START_NOT_STICKY
        }
        val q = (intent?.getIntExtra("q", 4) ?: 4).coerceIn(0, Presets.rates.size - 1)
        val l = (intent?.getIntExtra("l", 1) ?: 1).coerceIn(0, Presets.packetMs.size - 1)

        goForeground(host)
        engine?.stop()
        acquireLocks()
        running = true
        status = "Conectando..."
        val e = Engine(
            host, Presets.rates[q], Presets.channels[q],
            Presets.packetMs[l], Presets.prefill[l]
        ) { msg ->
            status = msg
        }
        engine = e
        e.start()
        return START_NOT_STICKY
    }

    private fun goForeground(host: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("audiolink", "AudioLink", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "audiolink")
        else Notification.Builder(this)
        @Suppress("DEPRECATION")
        val n = b.setContentTitle("AudioLink")
            .setContentText("Recibiendo audio de $host")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_media_pause, "Detener", stopPi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(1, n)
        }
    }

    private fun acquireLocks() {
        releaseLocks()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audiolink:wl").also { it.acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifi = wm.createWifiLock(mode, "audiolink:wifi").also { it.acquire() }
    }

    private fun releaseLocks() {
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifi?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wake = null
        wifi = null
    }

    private fun shutdown() {
        engine?.stop()
        engine = null
        releaseLocks()
        running = false
        status = "Detenido"
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        engine?.stop()
        releaseLocks()
        running = false
        super.onDestroy()
    }
}
