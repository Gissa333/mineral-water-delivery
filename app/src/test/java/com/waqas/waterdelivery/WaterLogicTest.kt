package com.waqas.waterdelivery

import com.waqas.waterdelivery.data.CartLine
import com.waqas.waterdelivery.data.ReportLogic
import com.waqas.waterdelivery.data.WaterLogic
import com.waqas.waterdelivery.data.WaterRemittance
import com.waqas.waterdelivery.data.WaterOrder
import com.waqas.waterdelivery.data.WaterDriver
import com.waqas.waterdelivery.data.WaterProduct
import com.waqas.waterdelivery.data.ProfileLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/** اختبارات نموذج البيانات: سلة وحالات وموقع وتتبع. */
class WaterLogicTest {

    @Test
    fun cartTotalAndCount() {
        val lines = listOf(
            CartLine(WaterProduct(id = "a", name = "كرتون", size = "330", price = 18.0), 2),
            CartLine(WaterProduct(id = "b", name = "جالون", size = "19", price = 25.0), 1)
        )
        assertEquals(61.0, WaterLogic.cartTotal(lines), 0.001)
        assertEquals(3, WaterLogic.cartCount(lines))
        assertTrue(WaterLogic.itemsText(lines).contains("× 2"))
    }

    @Test
    fun statusLabelsCoverAllStates() {
        assertEquals("جديد", WaterLogic.statusLabel(WaterOrder.STATUS_NEW))
        assertEquals("جاهز للتوصيل", WaterLogic.statusLabel(WaterOrder.STATUS_READY))
        assertEquals("أُسند لموظف", WaterLogic.statusLabel(WaterOrder.STATUS_ASSIGNED))
        assertEquals("تم الاستلام من المتجر", WaterLogic.statusLabel(WaterOrder.STATUS_PICKED_UP))
        assertEquals("في الطريق إليك", WaterLogic.statusLabel(WaterOrder.STATUS_ON_THE_WAY))
        assertEquals("وصل موظف التوصيل", WaterLogic.statusLabel(WaterOrder.STATUS_ARRIVED))
        assertEquals("تم التسليم", WaterLogic.statusLabel(WaterOrder.STATUS_DELIVERED))
        assertEquals(9, WaterOrder.ALL_STATUSES.size)
    }

    @Test
    fun seedProductsAreCompleteAndPriced() {
        val seed = WaterLogic.seedProducts(1000L)
        assertEquals(6, seed.size)
        assertTrue(seed.all { it.name.isNotBlank() && it.size.isNotBlank() })
        assertTrue(seed.all { it.price > 0 && it.available })
    }

    @Test
    fun priceFormatting() {
        assertEquals("18 ر.س", WaterLogic.formatPrice(18.0))
        assertEquals("18.50 ر.س", WaterLogic.formatPrice(18.5))
    }

    @Test
    fun parseCoordinatesFromTextAndMapsLinks() {
        val plain = WaterLogic.parseCoordinates("24.7136, 46.6753")
        assertNotNull(plain)
        assertEquals(24.7136, plain!!.first, 0.0001)
        val link = WaterLogic.parseCoordinates(
            "https://maps.google.com/?q=21.4858,39.1925"
        )
        assertNotNull(link)
        assertEquals(39.1925, link!!.second, 0.0001)
        val at = WaterLogic.parseCoordinates(
            "https://www.google.com/maps/@24.7136,46.6753,17z"
        )
        assertNotNull(at)
        assertNull(WaterLogic.parseCoordinates("حي النرجس"))
        assertNull(WaterLogic.parseCoordinates(""))
    }

    @Test
    fun distanceAndEventsAndCode() {
        val km = WaterLogic.distanceKm(24.7136, 46.6753, 21.4858, 39.1925)
        assertTrue(km in 800.0..900.0)
        assertEquals(0.0, WaterLogic.distanceKm(24.0, 46.0, 24.0, 46.0), 0.001)
        val events = WaterLogic.appendEvent("", "أُنشئ الطلب", 1000L)
        val more = WaterLogic.appendEvent(events, "خرج للتوصيل", 2000L)
        assertEquals(2, more.lines().size)
        assertEquals(4, WaterLogic.newConfirmationCode(123456789L).length)
    }

    @Test
    fun driverOnlineOnlyWithFreshHeartbeat() {
        val now = 1_000_000L
        assertTrue(WaterDriver(online = true, lastSeenAt = now - 30_000L)
            .isOnlineNow(now))
        assertTrue(!WaterDriver(online = true, lastSeenAt = now - 120_000L)
            .isOnlineNow(now))
        assertTrue(!WaterDriver(online = false, lastSeenAt = now)
            .isOnlineNow(now))
        assertTrue(!WaterDriver(online = true, lastSeenAt = 0L)
            .isOnlineNow(now))
    }

    @Test
    fun periodReportDeficitAndRemittance() {
        val anchor = System.currentTimeMillis()
        val (start, _) = ReportLogic.range(false, anchor)
        val h = 3_600_000L
        fun order(id: String, status: String, total: Double,
                  collected: Double, at: Long, items: String = "") =
            WaterOrder(id = id, status = status, total = total,
                collectedAmount = collected, createdAt = at,
                updatedAt = at + h, deliveryUid = "d1",
                deliveryName = "مندوب", itemsText = items,
                eventsText = if (status == WaterOrder.STATUS_DELIVERED)
                    "${at + h}|سُلّم الطلب وحُصّل" else "")
        val orders = listOf(
            order("1", WaterOrder.STATUS_DELIVERED, 100.0, 90.0, start + h,
                "مياه (كرتون) × 2 = 36 ر.س\nجالون (19 لتر) × 1 = 64 ر.س"),
            order("2", WaterOrder.STATUS_DELIVERED, 50.0, 50.0, start + 2 * h),
            order("3", WaterOrder.STATUS_NEW, 30.0, 0.0, start + 3 * h),
            order("4", WaterOrder.STATUS_CANCELLED, 20.0, 0.0, start + 4 * h)
        )
        val remittances = listOf(WaterRemittance(
            id = "r1", driverUid = "d1", driverName = "مندوب",
            amount = 100.0, createdAt = start + 5 * h))
        val r = ReportLogic.compute(orders, remittances, false, anchor)
        assertEquals(4, r.orders.size)
        assertEquals(180.0, r.sales, 0.001)
        assertEquals(2, r.deliveredOrders.size)
        assertEquals(140.0, r.collected, 0.001)
        assertEquals(1, r.pendingCount)
        assertEquals(30.0, r.pendingAmount, 0.001)
        assertEquals(1, r.cancelledCount)
        assertEquals(2, r.topItems[0].quantity)
        assertEquals(36.0, r.topItems[0].value, 0.001)
        assertEquals(40.0, r.driverAccounts[0].balance, 0.001)
        assertEquals(10.0, r.shortageAmount, 0.001)
        assertEquals(50.0, r.totalDeficit, 0.001)
        assertEquals(40.0, r.unremitted, 0.001)
        val monthly = ReportLogic.compute(orders, remittances, true, anchor)
        assertEquals(180.0, monthly.sales, 0.001)
        assertEquals(40.0,
            ReportLogic.driverBalance(orders, remittances, "d1"), 0.001)
        val settled = remittances + WaterRemittance(
            id = "r2", driverUid = "d1", amount = 40.0,
            createdAt = start + 6 * h)
        assertEquals(0.0,
            ReportLogic.driverBalance(orders, settled, "d1"), 0.001)
        assertTrue(ReportLogic.csvReport(r, "اليوم").contains("إجمالي العجز,50.0"))
        assertTrue(ReportLogic.textReport(r, "اليوم").contains("مندوب"))
    }

    @Test
    fun driverProfileFieldsEditableAndValidated() {
        assertEquals(
            listOf("name", "nationalId", "phone", "email", "photo"),
            ProfileLogic.FIELDS)
        assertNull(ProfileLogic.validate(
            "مندوب", "0500000000", "a@b.com", "1234567890"))
        assertNotNull(ProfileLogic.validate("", "0500000000", "a@b.com", "1"))
        assertNotNull(ProfileLogic.validate("مندوب", "0500000000", "a@b.com", ""))
        assertNotNull(ProfileLogic.validate("مندوب", "", "a@b.com", "1"))
        assertNotNull(ProfileLogic.validate("مندوب", "0500000000", "bad", "1"))
        val map = ProfileLogic.fieldMap(
            " مندوب ", " 0500000000 ", " a@b.com ", " 123 ",
            "data:image/jpeg;base64,AAAA")
        assertEquals("مندوب", map["name"])
        assertEquals("123", map["nationalId"])
        assertEquals("0500000000", map["phone"])
        assertTrue(map["photo"]!!.startsWith("data:image/"))
    }
}
