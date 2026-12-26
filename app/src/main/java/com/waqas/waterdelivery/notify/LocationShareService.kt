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
import com.waqas.waterdelivery.data.WaterOrder
import com.waqas.waterdelivery.net.FirebaseClient
import com.waqas.waterdelivery.ui.LocationHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/**
 * بث موقع المندوب الحي أثناء مهمة التوصيل فقط: خدمة أمامية بإشعار
 * واضح تستقبل GPS دقيقًا متصلًا، وتكتب الإحداثيات إلى الطلب على
 * السيرفر نحو كل 3 ثوانٍ (وأسرع عند حركة واضحة)، مع نبض أثناء
 * الوقوف، فيرى العميل والأدمن حركته في الوقت الفعلي على خرائطهما
 * الداخلية. تتوقف عند التسليم أو الإلغاء، وتستأنف عند إعادة فتح
 * خطوة التوصيل أو عودة الاتصال أو إعادة تشغيل الخدمة من النظام.
 * حالة البث ووقت آخر إرسال ناجح محفوظان ليعرضهما التطبيق بصدق:
 * لا يُدّعى أن البث يعمل وهو متوقف بإذن أو GPS أو اتصال.
 */
class LocationShareService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private var orderId: String = ""
    private var manager: LocationManager? = null
    private var lastLocation: Location? = null
    private var lastSentLocation: Location? = null
    private var lastAttemptAt = 0L
    private var sending = false
    private var checkingOrder = false
    private var heartbeatCount = 0
    private val handler = Handler(Looper.getMainLooper())

    // نبض كل 3 ثوانٍ: إعادة كتابة آخر موقع حديث مع وقت جديد حتى
    // أثناء الوقوف، وإعادة محاولة الاستماع والإرسال عند عودة
    // GPS أو الاتصال، وفحص حالة الطلب دوريًا للإيقاف عند الإلغاء.
    private val heartbeat = object : Runnable {
        override fun run() {
            heartbeatCount++
            if (!LocationHelper.hasFinePermission(this@LocationShareService)) {
                setStatus(STATUS_NO_PERMISSION)
            } else if (!LocationHelper.isGpsEnabled(this@LocationShareService)) {
                setStatus(STATUS_GPS_OFF)
                startListening()
            } else {
                startListening()
                val loc = lastLocation
                if (loc != null &&
                    System.currentTimeMillis() - loc.time <= FRESH_LOCATION_MS
                ) {
                    sendLocation(loc, force = true)
                } else {
                    refreshLastKnown()
                }
            }
            if (heartbeatCount % 5 == 0) checkOrderStillActive()
            handler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private fun sendLocation(location: Location, force: Boolean = false) {
        if (location.latitude == 0.0 && location.longitude == 0.0) return
        lastLocation = location
        val now = System.currentTimeMillis()
        val moved = lastSentLocation?.distanceTo(location) ?: Float.MAX_VALUE
        // وتيرة الكتابة نحو كل 3 ثوانٍ، وأسرع (حتى كل ثانية) عند
        // حركة واضحة 10 أمتار فأكثر حتى تظهر الحركة فورًا.
        val due = force || now - lastAttemptAt >= SEND_INTERVAL_MS ||
            (moved >= FAST_MOVE_METERS && now - lastAttemptAt >= 1_000L)
        if (!due || sending) return
        sending = true
        lastAttemptAt = now
        val lat = location.latitude
        val lng = location.longitude
        val currentOrder = orderId
        val sentLocation = Location(location)
        executor.execute {
            try {
                val client = FirebaseClient(this@LocationShareService)
                if (!client.isSignedIn || currentOrder.isBlank()) {
                    setStatus(STATUS_SEND_FAILED)
                } else {
                    // الطلب أولًا لأنه ما يقرأه العميل والأدمن؛ فشل
                    // تحديث ملف الموظف لا يمنع وصول الموقع.
                    client.patchOrder(
                        currentOrder,
                        mapOf(
                            "deliveryLat" to lat,
                            "deliveryLng" to lng,
                            "deliveryLocationAt" to now
                        )
                    )
                    lastSentLocation = sentLocation
                    setStatus(STATUS_BROADCASTING, successAt = now)
                    try { client.updateDriverLocation(lat, lng) }
                    catch (e: Exception) {}
                }
            } catch (e: Exception) {
                // انقطاع أو رفض: الحالة صريحة والنبض التالي يعيد المحاولة
                setStatus(STATUS_SEND_FAILED)
            } finally {
                sending = false
            }
        }
    }

    private fun refreshLastKnown() {
        val lm = manager ?: return
        if (!LocationHelper.hasFinePermission(this)) return
        try {
            val best = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { provider ->
                @Suppress("MissingPermission")
                try { lm.getLastKnownLocation(provider) } catch (e: Exception) { null }
            }.filter {
                System.currentTimeMillis() - it.time <= FRESH_LOCATION_MS
            }.maxByOrNull { it.time }
            if (best != null) {
                sendLocation(best, force = true)
            } else if (LocationHelper.isGpsEnabled(this)) {
                setStatus(STATUS_WAITING_GPS)
            }
        } catch (e: SecurityException) {
            setStatus(STATUS_NO_PERMISSION)
        }
    }

    /** يوقف البث إن سُلّم الطلب أو أُلغي أو فُك إسناده عن المندوب. */
    private fun checkOrderStillActive() {
        if (orderId.isBlank() || checkingOrder) return
        checkingOrder = true
        val currentOrder = orderId
        executor.execute {
            try {
                val client = FirebaseClient(this@LocationShareService)
                if (client.isSignedIn) {
                    val order = client.fetchOrder(currentOrder)
                    if (order == null ||
                        order.status == WaterOrder.STATUS_DELIVERED ||
                        order.status == WaterOrder.STATUS_CANCELLED ||
                        order.deliveryUid != client.uid
                    ) {
                        handler.post {
                            clearState(this@LocationShareService)
                            stopSelf()
                        }
                    }
                }
            } catch (e: Exception) {
                // تعذر الفحص لا يوقف البث؛ يعاد بعد 15 ثانية
            } finally {
                checkingOrder = false
            }
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            sendLocation(location)
        }
        @Deprecated("deprecated")
        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {
            startListening()
            refreshLastKnown()
        }
        override fun onProviderDisabled(p: String) {
            if (p == LocationManager.GPS_PROVIDER) setStatus(STATUS_GPS_OFF)
        }
    }

    override fun onCreate() {
        super.onCreate()
        orderId = prefs(this).getString(KEY_ORDER_ID, "") ?: ""
        val notification = sharingNotification(statusText())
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
            clearState(this)
            stopSelf()
            return START_NOT_STICKY
        }
        val extra = intent?.getStringExtra(EXTRA_ORDER_ID)
        if (!extra.isNullOrBlank()) orderId = extra
        if (orderId.isBlank()) {
            orderId = prefs(this).getString(KEY_ORDER_ID, "") ?: ""
        }
        if (orderId.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        prefs(this).edit().putString(KEY_ORDER_ID, orderId).apply()
        if (!LocationHelper.hasFinePermission(this)) {
            setStatus(STATUS_NO_PERMISSION)
        } else if (!LocationHelper.isGpsEnabled(this)) {
            setStatus(STATUS_GPS_OFF)
        } else if (lastSuccessAt(this) == 0L) {
            setStatus(STATUS_WAITING_GPS)
        }
        startListening()
        refreshLastKnown()
        handler.removeCallbacks(heartbeat)
        handler.postDelayed(heartbeat, HEARTBEAT_MS)
        return START_STICKY
    }

    private fun startListening() {
        if (!LocationHelper.hasFinePermission(this)) return
        manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val lm = manager ?: return
        try {
            // إعادة التسجيل نظيفة كل مرة حتى لا تتكرر المستمعات،
            // وتشمل مزودًا عاد للعمل بعد إطفائه.
            try { lm.removeUpdates(listener) } catch (e: Exception) {}
            // GPS كل ثانية ودون حد أدنى للمسافة: حركة أمتار قليلة تظهر
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                @Suppress("MissingPermission")
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1_000L, 0f, listener
                )
            }
            listOf(
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).filter { lm.isProviderEnabled(it) }.forEach { provider ->
                @Suppress("MissingPermission")
                lm.requestLocationUpdates(provider, 3_000L, 0f, listener)
            }
        } catch (e: SecurityException) {
            setStatus(STATUS_NO_PERMISSION)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(heartbeat)
        try { manager?.removeUpdates(listener) } catch (e: Exception) {}
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setStatus(status: String, successAt: Long = 0L) {
        val editor = prefs(this).edit().putString(KEY_STATUS, status)
        if (successAt > 0L) editor.putLong(KEY_LAST_SUCCESS_AT, successAt)
        editor.apply()
        try {
            getSystemService(NotificationManager::class.java).notify(
                SERVICE_NOTIFICATION_ID, sharingNotification(statusText())
            )
        } catch (e: Exception) {}
    }

    private fun statusText(): String {
        val last = lastSuccessAt(this)
        val lastText = if (last > 0L) {
            " • آخر إرسال ناجح " +
                SimpleDateFormat("h:mm:ss a", Locale("ar")).format(Date(last))
        } else ""
        return when (prefs(this).getString(KEY_STATUS, "")) {
            STATUS_BROADCASTING ->
                "📍 موقعك يُبث الآن للعميل والأدمن$lastText"
            STATUS_NO_PERMISSION ->
                "⚠️ البث متوقف: إذن الموقع الدقيق غير ممنوح"
            STATUS_GPS_OFF ->
                "⚠️ البث متوقف: فعّل خدمة الموقع GPS"
            STATUS_SEND_FAILED ->
                "⚠️ تعذر إرسال الموقع، يعاد تلقائيًا$lastText"
            else -> "📍 جارٍ التقاط موقعك لبدء البث الحي…"
        }
    }

    private fun sharingNotification(text: String): Notification {
        val channelId = "water_location_share"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "بث موقع التوصيل الحي",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار ثابت أثناء بث موقعك الحي للعميل والأدمن"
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
            .setContentTitle("📍 بث موقع التوصيل LIVE")
            .setContentText(text)
            .setContentIntent(PendingIntent.getActivity(this, 77, intent, flags))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.waqas.waterdelivery.STOP_LOCATION_SHARE"
        const val EXTRA_ORDER_ID = "order_id"
        const val STATUS_BROADCASTING = "broadcasting"
        const val STATUS_WAITING_GPS = "waiting_gps"
        const val STATUS_NO_PERMISSION = "no_permission"
        const val STATUS_GPS_OFF = "gps_off"
        const val STATUS_SEND_FAILED = "send_failed"
        private const val SERVICE_NOTIFICATION_ID = 2002
        private const val HEARTBEAT_MS = 3_000L
        private const val SEND_INTERVAL_MS = 3_000L
        private const val FAST_MOVE_METERS = 10f
        private const val FRESH_LOCATION_MS = 60_000L
        private const val PREFS = "water_location_broadcast"
        private const val KEY_ORDER_ID = "order_id"
        private const val KEY_STATUS = "status"
        private const val KEY_LAST_SUCCESS_AT = "last_success_at"

        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun activeOrderId(context: Context): String =
            prefs(context).getString(KEY_ORDER_ID, "") ?: ""

        fun status(context: Context): String =
            prefs(context).getString(KEY_STATUS, "") ?: ""

        fun lastSuccessAt(context: Context): Long =
            prefs(context).getLong(KEY_LAST_SUCCESS_AT, 0L)

        private fun clearState(context: Context) {
            prefs(context).edit().clear().apply()
        }

        fun start(context: Context, orderId: String) {
            prefs(context).edit().putString(KEY_ORDER_ID, orderId).apply()
            try {
                val intent = Intent(context, LocationShareService::class.java)
                    .putExtra(EXTRA_ORDER_ID, orderId)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else context.startService(intent)
            } catch (e: Exception) {
                // قد يرفض النظام البدء من الخلفية؛ يعاد عند فتح التطبيق
                prefs(context).edit()
                    .putString(KEY_STATUS, STATUS_SEND_FAILED).apply()
            }
        }

        fun stop(context: Context) {
            clearState(context)
            try {
                context.stopService(Intent(context, LocationShareService::class.java))
            } catch (e: Exception) {
                // متوقفة أصلًا
            }
        }
    }
}
