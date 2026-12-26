package com.waqas.waterdelivery.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.waqas.waterdelivery.MainActivity
import com.waqas.waterdelivery.R
import com.waqas.waterdelivery.data.WaterLogic
import com.waqas.waterdelivery.data.WaterOrder

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/**
 * إشعارات طلبات المياه: قناة عالية الأهمية بنغمة طلب قوية مدمجة
 * (res/raw/order_alert) واهتزاز قوي متكرر وإشعار منبثق يفتح
 * التطبيق على شاشة الطلبات.
 */
object OrderAlerts {

    const val ORDERS_CHANNEL_ID = "water_new_orders_strong"
    const val SERVICE_CHANNEL_ID = "water_order_watch"
    const val EXTRA_OPEN_ORDERS = "open_orders"

    private val vibrationPattern = longArrayOf(0, 450, 180, 450, 180, 700)

    fun orderSoundUri(context: Context): Uri =
        Uri.parse("android.resource://${context.packageName}/${R.raw.order_alert}")

    private fun alarmAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val orders = NotificationChannel(
            ORDERS_CHANNEL_ID,
            "طلبات توصيل جاهزة – نغمة قوية",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "نغمة قوية واهتزاز عند جاهزية طلب توصيل جديد"
            setSound(orderSoundUri(context), alarmAttributes())
            enableVibration(true)
            vibrationPattern = OrderAlerts.vibrationPattern
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(orders)
        val service = NotificationChannel(
            SERVICE_CHANNEL_ID,
            "استقبال الطلبات",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "إشعار ثابت خفيف أثناء عمل خدمة استقبال الطلبات"
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(service)
    }

    private fun openOrdersIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_ORDERS, true)
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getActivity(context, 42, intent, flags)
    }

    /** إشعار الخدمة الأمامية الثابت الخفيف. */
    fun serviceNotification(context: Context): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, SERVICE_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
        return builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("استقبال طلبات التوصيل يعمل")
            .setContentText("مياه وقاص: نرصد الطلبات الجاهزة للتوصيل وننبّهك بنغمة قوية")
            .setContentIntent(openOrdersIntent(context))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    /**
     * تنبيه طلب جديد: نغمة قوية تُشغّل فورًا بصوت عالٍ، اهتزاز
     * قوي متكرر، وإشعار منبثق عالي الأولوية.
     */
    fun notifyNewOrder(context: Context, order: WaterOrder) {
        createChannels(context)
        playStrongTone(context)
        vibrateStrong(context)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, ORDERS_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("🚚 طلب توصيل جاهز: ${order.customerName}")
            .setContentText(
                "الإجمالي ${WaterLogic.formatPrice(order.total)} – اضغط لعرض الطلب"
            )
            .setStyle(
                Notification.BigTextStyle().bigText(
                    "${order.itemsText}\nالإجمالي: ${WaterLogic.formatPrice(order.total)}" +
                        "\nالجوال: ${order.customerPhone}\nالعنوان: ${order.customerAddress}"
                )
            )
            .setContentIntent(openOrdersIntent(context))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .apply {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    setPriority(Notification.PRIORITY_MAX)
                    setSound(orderSoundUri(context))
                    setVibrate(vibrationPattern)
                }
            }
            .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(order.id.hashCode(), notification)
    }

    private fun playStrongTone(context: Context) {
        try {
            val player = MediaPlayer()
            player.setAudioAttributes(alarmAttributes())
            player.setDataSource(context, orderSoundUri(context))
            player.setVolume(1f, 1f)
            player.setOnCompletionListener { it.release() }
            player.setOnErrorListener { mp, _, _ -> mp.release(); true }
            player.prepare()
            player.start()
        } catch (e: Exception) {
            // يبقى الإشعار والاهتزاز عند تعذر تشغيل الصوت
        }
    }

    private fun vibrateStrong(context: Context) {
        try {
            val vibrator: Vibrator? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(VibratorManager::class.java)
                        ?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(
                    VibrationEffect.createWaveform(vibrationPattern, -1)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(vibrationPattern, -1)
            }
        } catch (e: Exception) {
            // الاهتزاز اختياري إن لم يدعمه الجهاز
        }
    }
}
