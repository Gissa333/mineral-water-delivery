package com.waqas.waterdelivery.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.waqas.waterdelivery.net.FirebaseClient
import java.util.concurrent.Executors

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/**
 * خدمة رصد الطلبات الجاهزة للتوصيل في الخلفية: تستطلع Firestore
 * كل 10 ثوانٍ وتطلق النغمة القوية عند طلب جاهز جديد غير مسند،
 * بلا تكرار للطلب نفسه وبلا نغمة للقديم عند أول رصد.
 */
class ReadyWatchService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var polling = false

    private val poller = object : Runnable {
        override fun run() {
            pollOnce()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        OrderAlerts.createChannels(this)
        val notification = OrderAlerts.serviceNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                SERVICE_NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(SERVICE_NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!polling) {
            polling = true
            handler.post(poller)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        polling = false
        handler.removeCallbacks(poller)
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun pollOnce() {
        executor.execute {
            try {
                val client = FirebaseClient(this)
                if (!client.isSignedIn) return@execute
                val profile = client.fetchMyDriverProfile()
                if (profile == null || !profile.approved) return@execute
                val orders = client.fetchReadyOrders()
                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val known = prefs.getStringSet(KEY_KNOWN_IDS, emptySet())
                    ?.toMutableSet() ?: mutableSetOf()
                val baselineDone = prefs.getBoolean(KEY_BASELINE_DONE, false)
                if (!baselineDone) {
                    known.addAll(orders.map { it.id })
                    prefs.edit()
                        .putStringSet(KEY_KNOWN_IDS, known)
                        .putBoolean(KEY_BASELINE_DONE, true)
                        .apply()
                    return@execute
                }
                val fresh = orders.filter { it.id !in known }
                if (fresh.isNotEmpty()) {
                    known.addAll(fresh.map { it.id })
                    prefs.edit().putStringSet(KEY_KNOWN_IDS, known).apply()
                    fresh.forEach { OrderAlerts.notifyNewOrder(this, it) }
                }
            } catch (e: Exception) {
                // تعذر مؤقت: المحاولة التالية بعد 10 ثوانٍ
            }
        }
    }

    companion object {
        const val ACTION_STOP = "com.waqas.waterdelivery.STOP_READY_WATCH"
        private const val SERVICE_NOTIFICATION_ID = 2001
        private const val POLL_INTERVAL_MS = 10_000L
        private const val PREFS = "water_ready_watch"
        private const val KEY_KNOWN_IDS = "known_order_ids"
        private const val KEY_BASELINE_DONE = "baseline_done"
        const val KEY_WATCH_ENABLED = "watch_enabled"

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_WATCH_ENABLED, true)

        fun setEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_WATCH_ENABLED, enabled).apply()
            if (enabled) start(context) else stop(context)
        }

        fun start(context: Context) {
            try {
                val intent = Intent(context, ReadyWatchService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else context.startService(intent)
            } catch (e: Exception) {
                // يعاد المحاولة عند فتح التطبيق
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, ReadyWatchService::class.java))
            } catch (e: Exception) {
                // متوقفة أصلًا
            }
        }
    }
}
