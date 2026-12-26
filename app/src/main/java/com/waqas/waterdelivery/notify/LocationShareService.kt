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
import android.os.IBinder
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

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val now = System.currentTimeMillis()
            if (now - lastSentAt < 4_000L) return
            lastSentAt = now
            val lat = location.latitude
            val lng = location.longitude
            val currentOrder = orderId
            executor.execute {
                try {
                    val client = FirebaseClient(this@LocationShareService)
                    if (!client.isSignedIn) return@execute
                    client.updateDriverLocation(lat, lng)
                    if (currentOrder.isNotBlank()) {
                        client.patchOrder(
                            currentOrder,
                            mapOf(
                                "deliveryLat" to lat,
                                "deliveryLng" to lng,
                                "deliveryLocationAt" to now
                            )
                        )
                    }
                } catch (e: Exception) {
                    // التحديث التالي بعد بضع ثوانٍ
                }
            }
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
        return START_STICKY
    }

    private fun startListening() {
        if (!LocationHelper.hasPermission(this)) return
        manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val lm = manager ?: return
        try {
            listOf(
                LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER
            ).filter { lm.isProviderEnabled(it) }.forEach { provider ->
                @Suppress("MissingPermission")
                lm.requestLocationUpdates(provider, 5_000L, 5f, listener)
                @Suppress("MissingPermission")
                lm.getLastKnownLocation(provider)?.let { listener.onLocationChanged(it) }
            }
        } catch (e: SecurityException) {
            // إذن الموقع غير ممنوح
        }
    }

    override fun onDestroy() {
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
