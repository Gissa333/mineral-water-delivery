package com.waqas.waterdelivery.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.waqas.waterdelivery.MainActivity
import com.waqas.waterdelivery.R
import com.waqas.waterdelivery.net.FirebaseClient
import com.waqas.waterdelivery.ui.LocationHelper
import java.util.concurrent.Executors

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/**
 * مشاركة موقع موظف التوصيل الحي أثناء التوصيل فقط: خدمة أمامية
 * بإشعار ثابت تحدّث إحداثياته في Firestore كل بضع ثوانٍ، فيراها
 * العميل والتحكم مباشرة، وتتوقف عند التسليم أو الإلغاء أو الإيقاف.
 */
class LocationShareService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private var orderId: String = ""
    private var lastSentAt = 0L
    private var manager: LocationManager? = null
    private var lastLocation: Location? = null
    private var sending = false
    private val handler = Handler(Looper.getMainLooper())

    // نبض دوري: حتى لو لم يتحرك الهاتف 5 أمتار، تُعاد كتابة آخر
    // إحداثيات مع وقت جديد كل 5 ثوانٍ، فيرى العميل أن التتبع حي
    // ولا تتجمد العلامة ووقت آخر تحديث أثناء الوقوف.
    private val heartbeat = object : Runnable {
        override fun run() {
            lastLocation?.let { sendLocation(it, force = true) }
                ?: refreshLastKnown()
            handler.postDelayed(this, 5_000L)
        }
    }

    private fun sendLocation(location: Location, force: Boolean = false) {
        lastLocation = location
        val now = System.currentTimeMillis()
        if (!force && now - lastSentAt < 3_000L) return
        if (sending) return
        sending = true
        lastSentAt = now
        val lat = location.latitude
        val lng = location.longitude
        val currentOrder = orderId
        executor.execute {
            try {
                val client = FirebaseClient(this@LocationShareService)
                if (client.isSignedIn) {
                    // الطلب أولًا لأنه ما يقرأه العميل والتحكم؛ فشل
                    // تحديث ملف الموظف لا يجوز أن يمنع وصول الموقع.
                    if (currentOrder.isNotBlank()) {
                        try {
                            client.patchOrder(
                                currentOrder,
                                mapOf(
                                    "deliveryLat" to lat,
                                    "deliveryLng" to lng,
                                    "deliveryLocationAt" to now
                                )
                            )
                        } catch (e: Exception) {}
                    }
                    try { client.updateDriverLocation(lat, lng) } catch (e: Exception) {}
                }
            } catch (e: Exception) {
                // النبض التالي بعد 5 ثوانٍ
            } finally {
                sending = false
            }
        }
    }

    private fun refreshLastKnown() {
        val lm = manager ?: return
        if (!LocationHelper.hasPermission(this)) return
        try {
            val best = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { provider ->
                @Suppress("MissingPermission")
                try { lm.getLastKnownLocation(provider) } catch (e: Exception) { null }
            }.maxByOrNull { it.time }
            if (best != null) sendLocation(best, force = true)
        } catch (e: SecurityException) {}
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            sendLocation(location)
        }
        @Deprecated("deprecated")
        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun onCreate() {
        super.onCreate()
        val notification = sharingNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                SERVICE_NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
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
        orderId = intent?.getStringExtra(EXTRA_ORDER_ID) ?: orderId
        startListening()
        handler.removeCallbacks(heartbeat)
        handler.post(heartbeat)
        return START_STICKY
    }

    private fun startListening() {
        if (!LocationHelper.hasPermission(this)) return
        manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val lm = manager ?: return
        try {
            listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).filter { lm.isProviderEnabled(it) }.forEach { provider ->
                // دون حد أدنى للمسافة: الوقوف لا يوقف التحديث.
                @Suppress("MissingPermission")
                lm.requestLocationUpdates(provider, 3_000L, 0f, listener)
            }
            refreshLastKnown()
        } catch (e: SecurityException) {
            // إذن الموقع غير ممنوح
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(heartbeat)
        try { manager?.removeUpdates(listener) } catch (e: Exception) {}
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun sharingNotification(): Notification {
        val channelId = "water_location_share"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "مشاركة موقع التوصيل",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار ثابت أثناء مشاركة موقعك الحي مع العميل والتحكم"
                setSound(null, null)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("📍 مشاركة موقع التوصيل تعمل")
            .setContentText("يرى العميل والتحكم موقعك مباشرة حتى التسليم")
            .setContentIntent(PendingIntent.getActivity(this, 77, intent, flags))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.waqas.waterdelivery.STOP_LOCATION_SHARE"
        const val EXTRA_ORDER_ID = "order_id"
        private const val SERVICE_NOTIFICATION_ID = 2002

        fun start(context: Context, orderId: String) {
            try {
                val intent = Intent(context, LocationShareService::class.java)
                    .putExtra(EXTRA_ORDER_ID, orderId)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else context.startService(intent)
            } catch (e: Exception) {
                // قد يرفض النظام البدء من الخلفية؛ يعاد عند فتح التطبيق
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, LocationShareService::class.java))
            } catch (e: Exception) {
                // متوقفة أصلًا
            }
        }
    }
}
