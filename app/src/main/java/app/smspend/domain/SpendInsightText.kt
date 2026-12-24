package app.smspend.domain

import app.smspend.util.paiseToCompactRupees
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Turns [SpendInsights.Insight]s into prompt evidence lines and no-Gemini fallback bullets. */
object SpendInsightText {

    /** "5-6 Dec", "5 Dec", "30 Nov-1 Dec". */
    fun dateRange(startMs: Long, endMs: Long, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.ENGLISH): String {
        val day = SimpleDateFormat("d", Locale.ENGLISH).apply { timeZone = zone }
        val dayMonth = SimpleDateFormat("d MMM", locale).apply { timeZone = zone }
        val cs = Calendar.getInstance(zone).apply { timeInMillis = startMs }
        val ce = Calendar.getInstance(zone).apply { timeInMillis = endMs }
        val sameDay = cs.get(Calendar.YEAR) == ce.get(Calendar.YEAR) && cs.get(Calendar.DAY_OF_YEAR) == ce.get(Calendar.DAY_OF_YEAR)
        return when {
            sameDay -> dayMonth.format(Date(startMs))
            cs.get(Calendar.MONTH) == ce.get(Calendar.MONTH) && cs.get(Calendar.YEAR) == ce.get(Calendar.YEAR) ->
                day.format(Date(startMs)) + "-" + dayMonth.format(Date(endMs))
            else -> dayMonth.format(Date(startMs)) + "-" + dayMonth.format(Date(endMs))
        }
    }

    private fun plural(n: Int, one: String, many: String) = if (n == 1) "$n $one" else "$n $many"

    private fun support(t: SpendInsights.Trip): String {
        val bits = mutableListOf<String>()
        if (t.tolls > 0) bits += plural(t.tolls, "toll payment", "toll payments")
        if (t.stays > 0) bits += plural(t.stays, "hotel/stay payment", "hotel/stay payments")
        if (t.diningAway > 0) bits += plural(t.diningAway, "meal at a place not used otherwise", "meals at places not used otherwise")
        return if (bits.isEmpty()) "" else "; nearby: " + bits.joinToString(", ")
    }

    const val MAX_TRIP_NAME_CHARS = 30

    /**
     * A user-typed trip name made safe to embed as plain data: letters, digits, spaces and
     * simple punctuation only, whitespace collapsed, at most [MAX_TRIP_NAME_CHARS] characters.
     */
    fun cleanTripName(raw: String): String =
        raw.map { c -> if (c.isLetterOrDigit() || c in ALLOWED_NAME_PUNCTUATION) c else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .take(MAX_TRIP_NAME_CHARS)
            .trim()

    private const val ALLOWED_NAME_PUNCTUATION = " .,-'&/"

    private fun tripLabel(t: SpendInsights.Trip, zone: TimeZone): String {
        val dates = dateRange(t.startMs, t.endMs, zone)
        val name = if (t.confirmed) cleanTripName(t.name) else ""
        return if (name.isNotEmpty()) "$name, $dates" else dates
    }

    /** Evidence lines for the Gemini prompt. Merchant names only for one-off purchases. */
    fun promptLines(insights: List<SpendInsights.Insight>, zone: TimeZone = TimeZone.getDefault()): List<String> =
        insights.take(4).map { i ->
            when (i.kind) {
                SpendInsights.InsightKind.FUEL_TRIPS -> {
                    val trips = i.trips.joinToString("; ") { t ->
                        val label = if (t.confirmed) "CONFIRMED by the user" else "likely"
                        val named = cleanTripName(t.name).takeIf { t.confirmed && it.isNotEmpty() }
                        "$label, around ${dateRange(t.startMs, t.endMs, zone)}" +
                            (if (named != null) ", user-given name: '$named'" else "") +
                            " (${plural(t.stops, "fuel stop", "fuel stops")}, " +
                            "${t.fuelPaise.paiseToCompactRupees()} fuel${support(t)})"
                    }
                    val confirmed = i.trips.count { it.confirmed }
                    val head = when (confirmed) {
                        0 -> plural(i.trips.size, "likely trip", "likely trips")
                        i.trips.size -> plural(i.trips.size, "trip", "trips") + " (confirmed by the user)"
                        else -> "${i.trips.size} trips ($confirmed confirmed by the user, the rest likely)"
                    }
                    "- Fuel trips: $head this month vs " +
                        "${i.lastMonthTrips} last month — $trips. Fuel is ${i.deltaPaise.paiseToCompactRupees()} higher than last month."
                }
                SpendInsights.InsightKind.ONE_OFF -> {
                    val p = i.oneOff!!
                    "- One-off purchase: ${i.categoryLabel} is ${i.deltaPaise.paiseToCompactRupees()} higher than last month; " +
                        "a single payment of ${p.amountPaise.paiseToCompactRupees()} to ${p.merchant.ifBlank { "one merchant" }} " +
                        "on ${dateRange(p.occurredAt, p.occurredAt, zone)} accounts for most of that rise."
                }
                SpendInsights.InsightKind.MORE_SMALL_ORDERS ->
                    "- More, smaller payments: ${i.categoryLabel} is ${i.deltaPaise.paiseToCompactRupees()} higher; " +
                        "${i.thisCount} payments this month averaging ${i.thisAvgPaise.paiseToCompactRupees()} vs " +
                        "${i.lastCount} last month averaging ${i.lastAvgPaise.paiseToCompactRupees()}."
                SpendInsights.InsightKind.FEWER_BIGGER_ORDERS ->
                    "- Fewer, bigger payments: ${i.categoryLabel} is ${i.deltaPaise.paiseToCompactRupees()} higher; " +
                        "${i.thisCount} payments this month averaging ${i.thisAvgPaise.paiseToCompactRupees()} vs " +
                        "${i.lastCount} last month averaging ${i.lastAvgPaise.paiseToCompactRupees()}."
            }
        }

    data class Bullet(val text: String, val tone: String)

    /** Deterministic bullets used when Gemini isn't available or fails. Always hedged ("likely"). */
    fun fallbackBullets(insights: List<SpendInsights.Insight>, zone: TimeZone = TimeZone.getDefault()): List<Bullet> =
        insights.take(4).map { i ->
            val more = if (i.deltaPaise > 0) "more" else "info"
            when (i.kind) {
                SpendInsights.InsightKind.FUEL_TRIPS -> {
                    val n = i.trips.size
                    val dates = i.trips.joinToString(", ") { tripLabel(it, zone) }
                    val confirmed = i.trips.count { it.confirmed }
                    val reason = when (confirmed) {
                        0 -> "likely because of " + plural(n, "trip", "trips")
                        n -> "because of " + (if (n == 1) "your trip" else "your $n trips")
                        else -> "because of " + plural(confirmed, "trip", "trips") + " you confirmed and " +
                            "likely ${n - confirmed} more"
                    }
                    val backed = buildList {
                        if (i.trips.any { it.tolls > 0 }) add("toll")
                        if (i.trips.any { it.stays > 0 }) add("hotel")
                        if (i.trips.any { it.diningAway > 0 }) add("meal")
                    }
                    Bullet(
                        "Fuel was ${i.deltaPaise.paiseToCompactRupees()} higher than last month, $reason" +
                            " (around $dates)" +
                            if (backed.isNotEmpty()) ", with ${backed.joinToString(" and ")} spends around the same dates." else ".",
                        more,
                    )
                }
                SpendInsights.InsightKind.ONE_OFF -> {
                    val p = i.oneOff!!
                    Bullet(
                        "${i.categoryLabel} was ${i.deltaPaise.paiseToCompactRupees()} higher than last month, mostly from one " +
                            "${p.amountPaise.paiseToCompactRupees()} payment" +
                            (if (p.merchant.isBlank()) "" else " to ${p.merchant}") +
                            " on ${dateRange(p.occurredAt, p.occurredAt, zone)}.",
                        more,
                    )
                }
                SpendInsights.InsightKind.MORE_SMALL_ORDERS -> Bullet(
                    "${i.categoryLabel} was ${i.deltaPaise.paiseToCompactRupees()} higher than last month, likely from more frequent " +
                        "smaller payments (${i.thisCount} averaging ${i.thisAvgPaise.paiseToCompactRupees()} vs ${i.lastCount} " +
                        "averaging ${i.lastAvgPaise.paiseToCompactRupees()}).",
                    more,
                )
                SpendInsights.InsightKind.FEWER_BIGGER_ORDERS -> Bullet(
                    "${i.categoryLabel} was ${i.deltaPaise.paiseToCompactRupees()} higher than last month, likely from fewer but " +
                        "bigger payments (${i.thisCount} averaging ${i.thisAvgPaise.paiseToCompactRupees()} vs ${i.lastCount} " +
                        "averaging ${i.lastAvgPaise.paiseToCompactRupees()}).",
                    more,
                )
            }
        }
}
