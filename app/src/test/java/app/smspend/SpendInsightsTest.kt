package app.smspend

import app.smspend.data.GeminiCategorizer
import app.smspend.data.TransactionEntity
import app.smspend.data.TrendsExplainHint
import app.smspend.domain.SpendInsightText
import app.smspend.domain.SpendInsights
import app.smspend.domain.SpendInsights.InsightKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** Test data only: synthetic transactions, fixed clock at 24 Dec 2026 (IST). */
class SpendInsightsTest {
    private val zone: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    private var nextId = 1L

    init {
        TimeZone.setDefault(zone)
    }

    private fun at(month: Int, day: Int, hour: Int = 10, minute: Int = 0, year: Int = 2026): Long =
        Calendar.getInstance(zone).apply {
            clear(); set(year, month - 1, day, hour, minute)
        }.timeInMillis

    private val now = at(12, 24, 20)
    private val decStart = at(12, 1, 0)
    private val novStart = at(11, 1, 0)
    private val janEnd = at(1, 1, 0, year = 2027)

    private fun tx(
        time: Long,
        rupees: Long,
        merchant: String,
        category: String,
        type: String = TransactionEntity.TYPE_DEBIT,
        statusTag: String = "",
        note: String = "",
        body: String = "",
    ) = TransactionEntity(
        id = nextId,
        smsId = nextId++,
        amountPaise = rupees * 100,
        merchantRaw = merchant,
        merchantKey = merchant.lowercase(),
        category = category,
        occurredAt = time,
        bodySnippet = body,
        sender = "AX-HDFCBK",
        type = type,
        statusTag = statusTag,
        note = note,
    )

    private fun fuel(month: Int, day: Int, rupees: Long = 1500, merchant: String = "HP Petrol Pump", hour: Int = 10, minute: Int = 0) =
        tx(at(month, day, hour, minute), rupees, merchant, "FUEL")

    /** Regular fills about every 8 days from August to November. */
    private fun regularHistory(): List<TransactionEntity> = listOf(
        fuel(8, 3), fuel(8, 11), fuel(8, 19), fuel(8, 27),
        fuel(9, 4), fuel(9, 12), fuel(9, 20), fuel(9, 28),
        fuel(10, 6), fuel(10, 14), fuel(10, 22), fuel(10, 30),
        fuel(11, 7, 1500), fuel(11, 15, 1500), fuel(11, 23, 1500),
    )

    private fun analyze(rows: List<TransactionEntity>) =
        SpendInsights.analyze(rows, novStart, decStart, janEnd, now, zone)

    private fun tripInsight(rows: List<TransactionEntity>) =
        analyze(rows).insights.firstOrNull { it.kind == InsightKind.FUEL_TRIPS }

    @Test
    fun twoTripsInDecember_areDetectedAndExplainHigherFuel() {
        val rows = regularHistory() + listOf(
            fuel(12, 5, 1600), fuel(12, 6, 1500),
            fuel(12, 14, 1500),
            fuel(12, 19, 1700), fuel(12, 20, 1500),
        )
        val r = analyze(rows)
        assertEquals(8.0, r.usualGapDays!!, 0.6)
        val trip = r.insights.first { it.kind == InsightKind.FUEL_TRIPS }
        assertEquals(2, trip.trips.size)
        assertEquals(0, trip.lastMonthTrips)
        assertEquals(3300_00L, trip.deltaPaise)
        val bullets = SpendInsightText.fallbackBullets(trip.let { listOf(it) }, zone)
        assertEquals(
            "Fuel was ₹3,300 higher than last month, likely because of 2 trips (around 5-6 Dec, 19-20 Dec).",
            bullets[0].text,
        )
    }

    @Test
    fun severalFillsOnOneJourney_countAsOneTrip() {
        val rows = regularHistory() + listOf(
            fuel(12, 4, 1500), fuel(12, 5, 1400), fuel(12, 6, 1500), fuel(12, 7, 1200),
            fuel(12, 16, 1500), fuel(12, 24, 1500),
        )
        val trip = tripInsight(rows)!!
        assertEquals(1, trip.trips.size)
        assertEquals(4, trip.trips[0].stops)
    }

    @Test
    fun duplicateSmsForOnePayment_isNotATrip() {
        val rows = regularHistory() + listOf(
            fuel(12, 6, 3000), tx(at(12, 6, 10, 1), 3000, "HP Petrol Pump", "FUEL"),
            fuel(12, 15, 1500), fuel(12, 23, 1500),
        )
        assertEquals(null, tripInsight(rows))
    }

    @Test
    fun flaggedDuplicate_isIgnored() {
        val rows = regularHistory() + listOf(
            fuel(12, 6, 3000),
            tx(at(12, 7), 3000, "Indian Oil", "FUEL", statusTag = GeminiCategorizer.DUPLICATE_NOTE),
        )
        assertEquals(null, tripInsight(rows))
    }

    @Test
    fun twoPaymentsAtSamePumpMinutesApart_areOneFill() {
        val rows = regularHistory() + listOf(
            fuel(12, 6, 1000), fuel(12, 6, 2000, minute = 4),
            fuel(12, 15, 1500), fuel(12, 23, 1500),
        )
        assertEquals(null, tripInsight(rows))
        val stops = SpendInsights.fuelStops(rows.filter { it.category == "FUEL" }, zone)
        assertEquals(1, stops.count { it.startMs >= decStart && it.startMs < at(12, 7, 0) })
    }

    @Test
    fun refundedFill_isNotATrip() {
        val rows = regularHistory() + listOf(
            fuel(12, 6, 1500), fuel(12, 7, 1500),
            tx(at(12, 8), 1500, "HP Petrol Pump", "CREDITS", type = TransactionEntity.TYPE_CREDIT, body = "Refund of Rs 1500"),
            fuel(12, 15, 1500), fuel(12, 23, 1500),
        )
        assertEquals(null, tripInsight(rows))
    }

    @Test
    fun frequentSmallFiller_withoutSupport_isNotATrip() {
        val rows = mutableListOf<TransactionEntity>()
        var t = at(9, 1)
        while (t < at(12, 1, 0)) {
            rows += tx(t, 300, "BPCL", "FUEL")
            t += 2 * 86_400_000L
        }
        rows += listOf(fuel(12, 3, 300, "BPCL"), fuel(12, 4, 300, "BPCL"), fuel(12, 6, 300, "BPCL"), fuel(12, 8, 300, "BPCL"))
        val r = analyze(rows)
        assertTrue(r.usualGapDays!! < 3.0)
        assertEquals(null, r.insights.firstOrNull { it.kind == InsightKind.FUEL_TRIPS })
    }

    @Test
    fun tripAcrossMonthBoundary_countsOnce_inTheMonthWithMostFuel() {
        val rows = regularHistory().filter { it.occurredAt < at(11, 23) } + listOf(
            fuel(11, 30, 1500), fuel(12, 1, 1600),
            fuel(12, 10, 2000), fuel(12, 18, 2000),
        )
        val r = analyze(rows)
        // Dec 1 (₹1,600) ≥ Nov 30 (₹1,500), so the boundary trip belongs to December, once.
        val trip = r.insights.first { it.kind == InsightKind.FUEL_TRIPS }
        assertEquals(1, trip.trips.size)
        assertEquals(0, trip.lastMonthTrips)
        val clusters = SpendInsights.tripClusters(r.fuelStops, r.closeGapDays, 1500_00L, r.usualGapDays, zone)
        assertEquals(1, clusters.size)
        assertEquals("30 Nov-1 Dec", SpendInsightText.dateRange(clusters[0].startMs, clusters[0].endMs, zone))
    }

    @Test
    fun sparseHistory_usesFallbackThreshold() {
        assertEquals(SpendInsights.DEFAULT_CLOSE_DAYS, SpendInsights.closeGapDays(null))
        val rows = listOf(fuel(11, 20), fuel(12, 5, 2000), fuel(12, 7, 2000))
        // Only 3 fills in history: too few for a personal baseline.
        val r = analyze(rows)
        assertEquals(null, r.usualGapDays)
        val trip = r.insights.first { it.kind == InsightKind.FUEL_TRIPS }
        assertEquals(1, trip.trips.size)
    }

    @Test
    fun sparseHistory_fillsFiveDaysApart_areNotATrip() {
        val rows = listOf(fuel(11, 20), fuel(12, 5, 2000), fuel(12, 10, 2000))
        assertEquals(null, tripInsight(rows))
    }

    @Test
    fun tollsAndHotelNearTrip_strengthenIt() {
        val rows = regularHistory() + listOf(
            fuel(12, 5, 1600), fuel(12, 6, 1500),
            tx(at(12, 5, 14), 240, "NHAI FASTag", "TRAVEL"),
            tx(at(12, 5, 21), 3200, "OYO Rooms", "TRAVEL"),
            fuel(12, 14), fuel(12, 22),
        )
        val trip = tripInsight(rows)!!
        assertEquals(1, trip.trips[0].tolls)
        assertEquals(1, trip.trips[0].stays)
        val line = SpendInsightText.promptLines(listOf(trip), zone).single()
        assertTrue(line, line.contains("1 toll payment"))
        assertTrue(line, line.contains("1 hotel/stay payment"))
    }

    @Test
    fun fuelNotHigher_saysNothingAboutTrips() {
        val rows = regularHistory() + listOf(fuel(11, 29, 1500)) +
            listOf(fuel(12, 5, 800), fuel(12, 6, 800), fuel(12, 20, 800))
        assertEquals(null, tripInsight(rows))
    }

    @Test
    fun oneOffPurchase_explainsCategoryRise() {
        val rows = mutableListOf<TransactionEntity>()
        for (d in listOf(3, 9, 15, 21, 27)) rows += tx(at(11, d), 1200, "Myntra", "SHOPPING")
        for (d in listOf(2, 8, 14)) rows += tx(at(12, d), 1100, "Myntra", "SHOPPING")
        rows += tx(at(12, 18), 24000, "Croma", "SHOPPING")
        val one = analyze(rows).insights.first { it.categoryKey == "SHOPPING" }
        assertEquals(InsightKind.ONE_OFF, one.kind)
        val text = SpendInsightText.fallbackBullets(listOf(one), zone)[0].text
        assertTrue(text, text.contains("mostly from one ₹24,000 payment to Croma on 18 Dec"))
    }

    @Test
    fun moreFrequentSmallOrders_detected() {
        val rows = mutableListOf<TransactionEntity>()
        for (d in listOf(2, 8, 14, 20, 26)) rows += tx(at(11, d), 900, "Swiggy", "FOOD_DINING")
        for (d in 1..20) rows += tx(at(12, d), 420, "Swiggy", "FOOD_DINING")
        val i = analyze(rows).insights.first { it.categoryKey == "FOOD_DINING" }
        assertEquals(InsightKind.MORE_SMALL_ORDERS, i.kind)
    }

    @Test
    fun prompt_includesDetectedFacts_andForbidsInventing() {
        val rows = regularHistory() + listOf(
            fuel(12, 5, 1600), fuel(12, 6, 1500), fuel(12, 14, 1500),
            fuel(12, 19, 1700), fuel(12, 20, 1500),
        )
        val lines = SpendInsightText.promptLines(analyze(rows).insights, zone)
        val gemini = GeminiCategorizer()
        val cats = listOf(TrendsExplainHint("Fuel", 7800_00, 4500_00, listOf("HP Petrol Pump" to 7800_00), 5, 3))
        val prompt = gemini.trendsBulletsPrompt(cats, emptyList(), now, lines)
        assertTrue(prompt, prompt.contains("Detected patterns"))
        assertTrue(prompt, prompt.contains("2 likely trips this month vs 0 last month"))
        assertTrue(prompt, prompt.contains("around 5-6 Dec"))
        assertTrue(prompt, prompt.contains("around 19-20 Dec"))
        assertTrue(prompt, prompt.contains("always hedge it"))
        assertTrue(prompt, prompt.contains("Never add trips, dates, counts"))
        assertFalse(prompt.contains("debited"))

        val plain = gemini.trendsBulletsPrompt(cats, emptyList(), now, emptyList())
        assertFalse(plain.contains("Detected patterns"))
        assertTrue(plain.contains("none were detected"))
    }
}
