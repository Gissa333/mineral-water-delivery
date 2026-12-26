package com.waqas.waterdelivery

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import com.waqas.waterdelivery.data.LiveMapMath
import com.waqas.waterdelivery.data.WaterLogic
import com.waqas.waterdelivery.data.WaterOrder
import com.waqas.waterdelivery.net.FirebaseClient
import com.waqas.waterdelivery.ui.LiveMapView
import com.waqas.waterdelivery.ui.Palette
import com.waqas.waterdelivery.ui.addFull
import com.waqas.waterdelivery.ui.column
import com.waqas.waterdelivery.ui.dp
import com.waqas.waterdelivery.ui.primaryButton
import com.waqas.waterdelivery.ui.softButton
import com.waqas.waterdelivery.ui.space
import com.waqas.waterdelivery.ui.text
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/**
 * تتبع LIVE داخل تطبيق المندوب نفسه بخريطة أصلية مرسومة على
 * Canvas داخل التطبيق، لا متصفح مضمّن ولا خرائط خارجية. منطقة
 * الخريطة في أعلى الشاشة بارتفاع صريح لا يقل عن 48% من
 * الشاشة، وتظهر حتى عند فشل بلاطات الخريطة بخريطة احتياطية
 * ملونة وعلامتين نابضتين. تُجلب إحداثيات المندوب كل 3 ثوانٍ
 * فتتحرك علامته في الوقت الفعلي أمام المندوب.
 */
class TrackingActivity : Activity() {

    private lateinit var client: FirebaseClient
    private lateinit var mapView: LiveMapView
    private lateinit var infoView: android.widget.TextView
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var orderId: String = ""
    private var targetLat: Double = 0.0
    private var targetLng: Double = 0.0
    private var targetLabel: String = ""
    private var lastOrder: WaterOrder? = null
    private var fetching = false
    private var lastFetchAt = 0L
    private var lastFetchError: String? = null

    private val poller = object : Runnable {
        override fun run() {
            fetch()
            handler.postDelayed(this, 3_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        orderId = intent?.getStringExtra(EXTRA_ORDER_ID) ?: ""
        targetLat = intent?.getDoubleExtra(EXTRA_TARGET_LAT, 0.0) ?: 0.0
        targetLng = intent?.getDoubleExtra(EXTRA_TARGET_LNG, 0.0) ?: 0.0
        targetLabel = intent?.getStringExtra(EXTRA_TARGET_LABEL) ?: ""
        client = FirebaseClient(this)
        val root = column(0)
        root.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        root.setBackgroundColor(Palette.BG)
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Palette.DEEP)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        }
        val title = text(
            "🔴 تتبع المندوب LIVE", 19f,
            Color.WHITE, bold = true
        )
        title.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        )
        titleBar.addView(title)
        titleBar.addView(softButton("رجوع") { finish() })
        root.addView(titleBar)

        // الخريطة أولًا في أعلى الشاشة وبارتفاع صريح مضمون:
        // 48% من الشاشة على الأقل ولا تقل عن 380dp أبدًا.
        mapView = LiveMapView(this)
        mapView.setDestinationLabel(targetLabel.ifBlank { "الوجهة" })
        mapView.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            LiveMapMath.mapHeightPx(
                resources.displayMetrics.heightPixels,
                resources.displayMetrics.density
            )
        )
        root.addView(mapView)

        val bottom = column()
        infoView = text("جارٍ جلب موقع المندوب…", 16f, Palette.INK)
        bottom.addFull(infoView)
        bottom.addFull(primaryButton("🎯 إعادة تمركز الخريطة على المندوب") {
            mapView.recenter()
        }, 10)
        bottom.addFull(space(4))
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Palette.BG)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(
                bottom,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(scroll)
        setContentView(root)
        fetch()
        handler.postDelayed(poller, 3_000L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun fetch() {
        if (orderId.isBlank() || fetching) return
        fetching = true
        executor.execute {
            try {
                val order = client.fetchOrder(orderId)
                runOnUiThread {
                    fetching = false
                    lastFetchAt = System.currentTimeMillis()
                    lastFetchError =
                        if (order == null) "لم يصل الطلب من الخادم بعد" else null
                    if (order != null) {
                        lastOrder = order
                        updateInfo(order)
                        pushToMap(order)
                    } else {
                        lastOrder?.let { updateInfo(it) }
                            ?: run {
                                infoView.text =
                                    "بانتظار وصول بيانات الطلب…\nآخر فحص: ${formatTime(lastFetchAt)}"
                            }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    fetching = false
                    lastFetchAt = System.currentTimeMillis()
                    lastFetchError = "تعذر تحديث الموقع الآن، يعاد الفحص تلقائيًا"
                    lastOrder?.let { updateInfo(it) }
                        ?: run {
                            infoView.text =
                                "تعذر الاتصال بالخادم، يعاد الفحص تلقائيًا كل 3 ثوانٍ…"
                        }
                }
            }
        }
    }

    private fun updateInfo(order: WaterOrder) {
        val lines = mutableListOf<String>()
        lines.add("🔴 مباشر داخل التطبيق • الحالة: ${WaterLogic.statusLabel(order.status)}")
        if (order.deliveryName.isNotBlank()) {
            lines.add("المندوب: ${order.deliveryName} – ${order.deliveryPhone}")
        }
        if (order.hasDeliveryLocation) {
            lines.add(
                "إحداثيات المندوب: ${order.deliveryLat}, ${order.deliveryLng}"
            )
            if (order.deliveryLocationAt > 0L) {
                lines.add("آخر تحديث لموقع المندوب: ${formatTime(order.deliveryLocationAt)}")
            }
            if (order.hasCustomerLocation) {
                val km = WaterLogic.distanceKm(
                    order.deliveryLat, order.deliveryLng,
                    order.customerLat, order.customerLng
                )
                lines.add("المسافة إلى العميل: ${WaterLogic.formatDistance(km)}")
            }
        } else {
            lines.add(
                "بانتظار بدء مشاركة موقع المندوب؛ ستظهر علامته على " +
                    "الخريطة الداخلية تلقائيًا فور وصول أول إحداثيات."
            )
        }
        if (targetLat != 0.0 || targetLng != 0.0) {
            lines.add("${targetLabel.ifBlank { "الوجهة" }}: $targetLat, $targetLng")
        } else if (order.hasCustomerLocation) {
            lines.add("موقع العميل: ${order.customerLat}, ${order.customerLng}")
        }
        if (lastFetchAt > 0L) {
            lines.add("آخر فحص من الخادم: ${formatTime(lastFetchAt)} (يتجدد كل 3 ثوانٍ)")
        }
        lastFetchError?.let { lines.add(it) }
        infoView.text = lines.joinToString("\n")
    }

    private fun pushToMap(order: WaterOrder) {
        val destLat = if (targetLat != 0.0 || targetLng != 0.0) targetLat else order.customerLat
        val destLng = if (targetLat != 0.0 || targetLng != 0.0) targetLng else order.customerLng
        mapView.updateMarkers(
            destLat, destLng,
            order.deliveryLat, order.deliveryLng
        )
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("h:mm:ss a", Locale("ar")).format(Date(millis))

    companion object {
        const val EXTRA_ORDER_ID = "order_id"
        const val EXTRA_TARGET_LAT = "target_lat"
        const val EXTRA_TARGET_LNG = "target_lng"
        const val EXTRA_TARGET_LABEL = "target_label"
    }
}
