package app.smspend.domain

import app.smspend.data.TransactionEntity
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Plain-Kotlin detection of likely CAUSES behind month-over-month spend changes,
 * used as evidence for the Trends "What changed" summary (Gemini phrases them;
 * [fallbackBullets] words them without Gemini).
 *
 * Patterns:
 *  1. Fuel trips — fuel fills clustered unusually close together compared with the
 *     user's own usual gap between fills (likely a road trip).
 *  2. One-off purchase — a single unusually large payment explains most of a
 *     category's rise.
 *  3. Order pattern — a rise driven by more, smaller payments (frequent small
 *     orders) or by fewer, bigger payments.
 *
 * Everything here is deterministic and side-effect free so it can be unit tested.
 */
object SpendInsights {

    /** Bump whenever detection thresholds or wording change (invalidates any cached summary). */
    const val LOGIC_VERSION = 1

    private const val HOUR_MS = 3_600_000L
    private const val DAY_MS = 86_400_000L

    // ---- Tunables (documented in the PR) ----------------------------------------------
    /** Same amount + same merchant within this window = one payment reported twice. */
    const val DUPLICATE_WINDOW_MS = 6 * HOUR_MS
    /** Fuel payments at the same pump within this window = one fill (split / top-up). */
    const val SAME_PUMP_WINDOW_MS = 12 * HOUR_MS
    /** Any fuel payments within this window = one stop (e.g. two bikes filled together). */
    const val SAME_STOP_WINDOW_MS = 2 * HOUR_MS
    /** Fills closer than this are one stop even across a day boundary (late night + early morning). */
    const val OVERNIGHT_STOP_MS = 6 * HOUR_MS
    /** Minimum fills in history before the user's own usual gap is trusted. */
    const val MIN_FILLS_FOR_BASELINE = 4
    /** Fallback "close together" limit (days) when history is too sparse. */
    const val DEFAULT_CLOSE_DAYS = 3
    /** "Close together" = at most this share of the usual gap… */
    const val CLOSE_GAP_FRACTION = 0.5
    /** …but never more than this many days, and never less than [MIN_CLOSE_DAYS]. */
    const val MAX_CLOSE_DAYS = 4
    const val MIN_CLOSE_DAYS = 1
    /** A trip must spend at least this share of a typical fill. */
    const val MIN_TRIP_FILL_FRACTION = 0.6
    /** Trip spend must cover at least this share of the fuel increase to explain it. */
    const val TRIP_EXPLAINS_FRACTION = 0.5
    const val MIN_FUEL_INCREASE_PAISE = 30_000L
    const val ONE_OFF_MIN_SHARE = 0.6
    const val ONE_OFF_MIN_VS_TYPICAL = 2.5
    const val PATTERN_MIN_RISE_FRACTION = 0.2
    /** Fuel must rise by at least this share of last month's fuel before trips are offered as the reason. */
    const val MIN_FUEL_RISE_FRACTION = 0.15
    /** Same-day candidate: fills at different pumps at least this far apart. */
    const val SAME_DAY_MIN_GAP_MS = 3 * HOUR_MS
    /** Same-day candidate: each fill at least this share of a typical fill. */
    const val SAME_DAY_MIN_FILL_FRACTION = 0.5
    /** Days added around the usual "close" limit when answers clearly say trips were missed. */
    const val LEARNED_WIDEN_DAYS = 1

    enum class InsightKind { FUEL_TRIPS, ONE_OFF, MORE_SMALL_ORDERS, FEWER_BIGGER_ORDERS }

    /** One detected, numbers-backed reason. All amounts in paise. */
    data class Insight(
        val kind: InsightKind,
        val categoryKey: String,
        val categoryLabel: String,
        /** This month so far minus last month (full). */
        val deltaPaise: Long,
        /** Trips this month (FUEL_TRIPS). */
        val trips: List<Trip> = emptyList(),
        /** Trip count last month, for comparison. */
        val lastMonthTrips: Int = 0,
        /** Spend inside this month's trips. */
        val tripSpendPaise: Long = 0,
        /** The one-off payment (ONE_OFF). */
        val oneOff: Payment? = null,
        val thisCount: Int = 0,
        val lastCount: Int = 0,
        val thisAvgPaise: Long = 0,
        val lastAvgPaise: Long = 0,
    )

    data class Payment(
        val occurredAt: Long,
        val amountPaise: Long,
        val merchant: String,
    )

    /** A fuel stop: one or more fuel payments on the same day / same pump. */
    data class FuelStop(
        val startMs: Long,
        val endMs: Long,
        val amountPaise: Long,
        val paymentCount: Int,
        /** (time, amount) of each payment folded into this stop. */
        val payments: List<Pair<Long, Long>> = emptyList(),
        val sourceKeys: List<String> = emptyList(),
        val merchants: List<String> = emptyList(),
    )

    /** One fuel payment after duplicate removal (used for same-day trip candidates). */
    data class FuelPayment(val at: Long, val amountPaise: Long, val merchant: String, val sourceKey: String)

    data class Trip(
        val startMs: Long,
        val endMs: Long,
        val fuelPaise: Long,
        val stops: Int,
        val tolls: Int = 0,
        val stays: Int = 0,
        val diningAway: Int = 0,
        val payments: List<Pair<Long, Long>> = emptyList(),
        /** Every fill happened on one calendar day (asked about, never counted unless confirmed/learned). */
        val sameDay: Boolean = false,
        val differentPumps: Boolean = false,
        /** Stable identity: sorted immutable source keys (sms:<id>) of the fuel payments. */
        val sourceKeys: List<String> = emptyList(),
        /** User's answer, if any. */
        val verdict: TripVerdict = TripVerdict.NONE,
        /** User-given short name for a confirmed trip. */
        val name: String = "",
        /** Counted in summaries (detected/learned and not rejected, or confirmed). */
        val counted: Boolean = true,
        /** Worth asking the user about (plausible). */
        val askable: Boolean = true,
        // Features kept for learning
        val maxGapDays: Int = 0,
        val usualGapDays: Double? = null,
        val typicalFillPaise: Long = 0,
    ) {
        val confirmed: Boolean get() = verdict == TripVerdict.YES
        val rejected: Boolean get() = verdict == TripVerdict.NO
        val supportingSignals: Int get() = (if (tolls > 0) 1 else 0) + (if (stays > 0) 1 else 0) + (if (diningAway > 0) 1 else 0)
    }

    enum class TripVerdict { NONE, YES, NO, DISMISSED }

    /** One stored answer, as the detector needs it (plain data, no Room types). */
    data class TripAnswer(
        val id: Long,
        val verdict: TripVerdict,
        val name: String,
        val sourceKeys: Set<String>,
        val startMs: Long,
        val endMs: Long,
        val sameDay: Boolean,
    )

    data class Result(
        val insights: List<Insight>,
        /** Every trip candidate found (counted or not, answered or not), oldest first. */
        val candidates: List<Trip> = emptyList(),
        /** Best unanswered candidate to ask about next, if any. */
        val question: Trip? = null,
        val fuelStops: List<FuelStop>,
        val usualGapDays: Double?,
        val closeGapDays: Int,
    )

    // ---- Entry point -------------------------------------------------------------------

    /**
     * [rows] should cover the lookback (history for the baseline) through now.
     * Windows are [thisStart, thisEnd) and [lastStart, thisStart).
     */
    fun analyze(
        rows: List<TransactionEntity>,
        lastStart: Long,
        thisStart: Long,
        thisEnd: Long,
        nowMs: Long,
        zone: TimeZone = TimeZone.getDefault(),
        answers: List<TripAnswer> = emptyList(),
    ): Result {
        val debits = countableSpend(rows)
        val credits = rows.filter { it.isCredit() && it.countsTowardTotals() }

        val fuelPayments = removeRefunded(
            debits.filter { isFuel(it) },
            credits.filter { isFuel(it) || looksLikeFuelRefund(it) },
        )
        val stops = fuelStops(fuelPayments, zone)
        val baseline = usualGapDays(stops)
        val baseClose = closeGapDays(baseline)
        val model = TripLearning.model(answers)
        val closeDays = baseClose + if (model.widenClusters) LEARNED_WIDEN_DAYS else 0
        val typicalFill = medianLong(stops.map { it.amountPaise }) ?: 0L

        val tolls = debits.filter { isToll(it) }
        val stays = debits.filter { isStay(it) }
        val dining = debits.filter { categoryKey(it) == SpendCategory.FOOD_DINING.name }

        val frequentSmall = baseline != null && baseline < 3.0
        val multiDay = tripClusters(stops, closeDays, typicalFill, baseline, zone)
            .map { c -> withSupport(c, tolls, stays, dining, zone) }
            .map { c ->
                val backed = c.supportingSignals > 0
                val detected = !frequentSmall || backed
                val strictDrop = model.strictClusters && !backed
                c.copy(
                    counted = (detected || (frequentSmall && model.countFrequentSmall)) && !strictDrop,
                    // Frequent small fillers aren't asked about unless something backs the cluster
                    // up — unless strict mode stopped counting it, so the user can correct that.
                    askable = !frequentSmall || backed || strictDrop,
                    maxGapDays = maxGapDays(c, stops, zone),
                    usualGapDays = baseline,
                    typicalFillPaise = typicalFill,
                )
            }
        val sameDay = sameDayCandidates(dedupeFuel(fuelPayments), stops, typicalFill, baseline, zone)
            .map { c -> withSupport(c, tolls, stays, dining, zone) }
            .filter { sd -> multiDay.none { overlaps(sd, it) } }
            .map { c ->
                c.copy(
                    counted = model.countSameDay || c.supportingSignals > 0 && model.countSameDayWithSupport,
                    askable = true,
                    usualGapDays = baseline,
                    typicalFillPaise = typicalFill,
                )
            }

        val matched = matchAnswers((multiDay + sameDay).sortedBy { it.startMs }, answers, zone)
        val candidates = matched.map { t ->
            when (t.verdict) {
                TripVerdict.YES -> t.copy(counted = true)
                TripVerdict.NO -> t.copy(counted = false)
                else -> t
            }
        }
        val countedTrips = candidates.filter { it.counted }

        val insights = mutableListOf<Insight>()
        fuelTripInsight(debits, countedTrips, lastStart, thisStart, thisEnd)?.let { insights += it }

        val byCat = debits.groupBy { categoryKey(it) }
        for ((key, txs) in byCat) {
            if (key == SpendCategory.FUEL.name && insights.any { it.kind == InsightKind.FUEL_TRIPS }) continue
            val thisTxs = txs.filter { it.occurredAt in thisStart until thisEnd }
            val lastTxs = txs.filter { it.occurredAt in lastStart until thisStart }
            categoryInsight(key, thisTxs, lastTxs, nowMs, thisStart, lastStart)?.let { insights += it }
        }
        return Result(
            insights = insights.sortedByDescending { abs(it.deltaPaise) },
            fuelStops = stops,
            usualGapDays = baseline,
            closeGapDays = closeDays,
            candidates = candidates,
            question = pickQuestion(candidates, lastStart, nowMs),
        )
    }

    private fun overlaps(a: Trip, b: Trip): Boolean = a.startMs <= b.endMs && b.startMs <= a.endMs

    private fun maxGapDays(t: Trip, stops: List<FuelStop>, zone: TimeZone): Int {
        val inTrip = stops.filter { it.startMs >= t.startMs && it.startMs <= t.endMs }
        return inTrip.zipWithNext { x, y -> (dayIndex(y.startMs, zone) - dayIndex(x.startMs, zone)).toInt() }.maxOrNull() ?: 0
    }

    /**
     * Same-day candidates: one same-day stop made of 2+ fills at DIFFERENT pumps, at least
     * [SAME_DAY_MIN_GAP_MS] apart, each at least half a typical fill. Never counted on its own.
     */
    fun sameDayCandidates(
        deduped: List<TransactionEntity>,
        stops: List<FuelStop>,
        typicalFillPaise: Long,
        usualGap: Double?,
        zone: TimeZone = TimeZone.getDefault(),
    ): List<Trip> {
        val byKey = deduped.associateBy { it.effectiveSourceKey() }
        val out = mutableListOf<Trip>()
        for (s in stops) {
            if (s.payments.size < 2) continue
            val pays = s.sourceKeys.mapNotNull { byKey[it] }.sortedBy { it.occurredAt }
            if (pays.size < 2) continue
            if (pays.map { dayIndex(it.occurredAt, zone) }.distinct().size != 1) continue
            if (pays.map { merchantOf(it) }.distinct().size < 2) continue
            if (pays.zipWithNext { a, b -> b.occurredAt - a.occurredAt }.none { it >= SAME_DAY_MIN_GAP_MS }) continue
            if (typicalFillPaise > 0 && pays.any { it.amountPaise < typicalFillPaise * SAME_DAY_MIN_FILL_FRACTION }) continue
            out += Trip(
                startMs = pays.first().occurredAt,
                endMs = pays.last().occurredAt,
                fuelPaise = pays.sumOf { it.amountPaise },
                stops = pays.size,
                payments = pays.map { it.occurredAt to it.amountPaise },
                sameDay = true,
                differentPumps = true,
                sourceKeys = pays.map { it.effectiveSourceKey() }.sorted(),
                counted = false,
            )
        }
        return out
    }

    /**
     * Attaches stored answers to candidates. Source keys (sms:<id>, stable across rescans) win;
     * otherwise overlapping dates of the same kind (same-day vs multi-day) match, so a late SMS
     * or a new fill that extends a trip keeps the answer. Each answer is used once.
     */
    fun matchAnswers(candidates: List<Trip>, answers: List<TripAnswer>, zone: TimeZone = TimeZone.getDefault()): List<Trip> {
        if (answers.isEmpty()) return candidates
        val used = mutableSetOf<Long>()
        val result = candidates.toMutableList()
        // 1. shared source keys, best overlap first
        val pairs = mutableListOf<Triple<Int, TripAnswer, Int>>()
        candidates.forEachIndexed { i, c ->
            for (a in answers) {
                val shared = c.sourceKeys.count { it in a.sourceKeys }
                if (shared > 0) pairs += Triple(i, a, shared)
            }
        }
        for ((i, a, _) in pairs.sortedByDescending { it.third }) {
            if (a.id in used || result[i].verdict != TripVerdict.NONE) continue
            used += a.id
            result[i] = result[i].copy(verdict = a.verdict, name = a.name)
        }
        // 2. overlapping days, same kind
        candidates.forEachIndexed { i, c ->
            if (result[i].verdict != TripVerdict.NONE) return@forEachIndexed
            val cs = dayIndex(c.startMs, zone)
            val ce = dayIndex(c.endMs, zone)
            val a = answers.filter { it.id !in used && it.sameDay == c.sameDay }
                .filter { dayIndex(it.startMs, zone) <= ce && cs <= dayIndex(it.endMs, zone) }
                .maxByOrNull { it.id } ?: return@forEachIndexed
            used += a.id
            result[i] = result[i].copy(verdict = a.verdict, name = a.name)
        }
        return result
    }

    /**
     * Next question: unanswered (not dismissed) plausible candidates from last month or this
     * month, most useful first — counted before uncounted, supported before unsupported,
     * this month before last, then most recent.
     */
    fun pickQuestion(candidates: List<Trip>, lastStart: Long, nowMs: Long): Trip? =
        candidates
            .filter { it.verdict == TripVerdict.NONE && it.askable && it.endMs >= lastStart && it.startMs <= nowMs }
            .sortedWith(
                compareByDescending<Trip> { it.counted }
                    .thenByDescending { it.supportingSignals }
                    .thenByDescending { it.startMs },
            )
            .firstOrNull()

    // ---- Shared filtering --------------------------------------------------------------

    internal fun categoryKey(tx: TransactionEntity): String =
        if (tx.category == "FOOD_DELIVERY") SpendCategory.FOOD_DINING.name else tx.category

    /** Debits that count in totals, minus paired self-transfer legs, in real spend categories. */
    fun countableSpend(rows: List<TransactionEntity>): List<TransactionEntity> =
        PeriodAccounting.netPeriod(rows).countableDebits
            .filter { SpendCategory.countsAsSpend(categoryKey(it)) }
            .sortedBy { it.occurredAt }

    private fun text(tx: TransactionEntity): String =
        (tx.merchantRaw + " " + tx.merchantKey + " " + tx.note).lowercase(Locale.US)

    private fun hasWord(hay: String, words: List<String>): Boolean = words.any { w ->
        Regex("(^|[^a-z])" + Regex.escape(w) + "([^a-z]|$)").containsMatchIn(hay)
    }

    private val fuelWords = listOf("petrol", "diesel", "fuel", "hpcl", "bpcl", "iocl", "indian oil", "nayara", "filling station", "fuel station", "service station", "hp petrol", "cng")
    private val tollWords = listOf("toll", "tolls", "fastag", "fast tag", "nhai")
    private val stayWords = listOf("hotel", "hotels", "resort", "oyo", "airbnb", "lodge", "homestay", "treebo", "fabhotel", "inn", "residency", "suites")

    fun isFuel(tx: TransactionEntity): Boolean =
        categoryKey(tx) == SpendCategory.FUEL.name || hasWord(text(tx), fuelWords)

    fun isToll(tx: TransactionEntity): Boolean = !isFuel(tx) && hasWord(text(tx), tollWords)

    fun isStay(tx: TransactionEntity): Boolean =
        !isFuel(tx) && (hasWord(text(tx), stayWords) || hasWord(tx.note.lowercase(Locale.US), listOf("stay", "hotel")))

    private fun looksLikeFuelRefund(tx: TransactionEntity): Boolean =
        isFuel(tx) || tx.bodySnippet.lowercase(Locale.US).let { b -> "refund" in b || "revers" in b }

    /**
     * Drops a fuel debit reversed by a later credit of the same amount within 7 days, when
     * that credit is itself fuel-related or says refund/reversal.
     */
    internal fun removeRefunded(
        debits: List<TransactionEntity>,
        credits: List<TransactionEntity>,
    ): List<TransactionEntity> {
        if (credits.isEmpty()) return debits
        val used = mutableSetOf<Long>()
        val refunded = mutableSetOf<Long>()
        for (c in credits.sortedBy { it.occurredAt }) {
            val match = debits.lastOrNull { d ->
                d.id !in refunded && c.id !in used &&
                    d.amountPaise == c.amountPaise &&
                    c.occurredAt >= d.occurredAt && c.occurredAt - d.occurredAt <= 7 * DAY_MS
            } ?: continue
            refunded += match.id
            used += c.id
        }
        return debits.filterNot { it.id in refunded }
    }

    // ---- Fuel stops --------------------------------------------------------------------

    private fun merchantOf(tx: TransactionEntity): String =
        tx.merchantKey.ifBlank { tx.merchantRaw }.trim().lowercase(Locale.US)

    private fun dayIndex(ms: Long, zone: TimeZone): Long {
        val cal = Calendar.getInstance(zone).apply { timeInMillis = ms }
        val offset = cal.get(Calendar.ZONE_OFFSET) + cal.get(Calendar.DST_OFFSET)
        return Math.floorDiv(ms + offset, DAY_MS)
    }

    /**
     * Collapses fuel payments into stops:
     *  - same amount + same merchant within 6 h → duplicate report, counted once;
     *  - same pump within 12 h → one fill (split payment or top-up), amounts added;
     *  - any payments within 2 h, or within 6 h on the same day → one stop;
     *  - otherwise payments on the same calendar day → one stop.
     */
    fun dedupeFuel(payments: List<TransactionEntity>): List<TransactionEntity> {
        val deduped = mutableListOf<TransactionEntity>()
        for (p in payments.sortedBy { it.occurredAt }) {
            val dup = deduped.any { q ->
                q.amountPaise == p.amountPaise && merchantOf(q) == merchantOf(p) &&
                    p.occurredAt - q.occurredAt <= DUPLICATE_WINDOW_MS
            }
            if (!dup) deduped += p
        }
        return deduped
    }

    fun fuelStops(payments: List<TransactionEntity>, zone: TimeZone = TimeZone.getDefault()): List<FuelStop> {
        val deduped = dedupeFuel(payments)
        // 2. group into stops
        data class Acc(var start: Long, var end: Long, var amount: Long, var count: Int, val merchants: MutableSet<String>, val payments: MutableList<Pair<Long, Long>>, val keys: MutableList<String>)
        val stops = mutableListOf<Acc>()
        for (p in deduped) {
            val last = stops.lastOrNull()
            val gap = if (last == null) Long.MAX_VALUE else p.occurredAt - last.end
            val samePump = last != null && merchantOf(p) in last.merchants
            val sameDay = last != null && dayIndex(p.occurredAt, zone) == dayIndex(last.end, zone)
            val join = last != null && (
                (samePump && gap <= SAME_PUMP_WINDOW_MS) ||
                    gap <= SAME_STOP_WINDOW_MS ||
                    (sameDay && gap <= OVERNIGHT_STOP_MS) ||
                    sameDay
                )
            if (join && last != null) {
                last.end = p.occurredAt
                last.amount += p.amountPaise
                last.count += 1
                last.merchants += merchantOf(p)
                last.payments += p.occurredAt to p.amountPaise
                last.keys += p.effectiveSourceKey()
            } else {
                stops += Acc(p.occurredAt, p.occurredAt, p.amountPaise, 1, mutableSetOf(merchantOf(p)), mutableListOf(p.occurredAt to p.amountPaise), mutableListOf(p.effectiveSourceKey()))
            }
        }
        return stops.map { FuelStop(it.start, it.end, it.amount, it.count, it.payments.toList(), it.keys.toList(), it.merchants.toList()) }
    }

    // ---- Baseline ----------------------------------------------------------------------

    private fun medianLong(values: List<Long>): Long? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        return s[s.size / 2]
    }

    private fun medianDouble(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }

    /**
     * The user's usual gap between fills, in days: the median gap between consecutive
     * stops. Null when there are fewer than [MIN_FILLS_FOR_BASELINE] stops.
     */
    fun usualGapDays(stops: List<FuelStop>): Double? {
        if (stops.size < MIN_FILLS_FOR_BASELINE) return null
        val gaps = stops.zipWithNext { a, b -> (b.startMs - a.startMs).toDouble() / DAY_MS }
        return medianDouble(gaps)
    }

    /** Largest gap (whole days) that still counts as "unusually close together". */
    fun closeGapDays(usual: Double?): Int {
        if (usual == null) return DEFAULT_CLOSE_DAYS
        val raw = Math.floor(usual * CLOSE_GAP_FRACTION).toInt()
        return min(MAX_CLOSE_DAYS, max(MIN_CLOSE_DAYS, raw))
    }

    // ---- Trips -------------------------------------------------------------------------

    /** Groups consecutive stops whose gap is within [closeDays] calendar days. */
    fun tripClusters(
        stops: List<FuelStop>,
        closeDays: Int,
        typicalFillPaise: Long,
        usualGap: Double?,
        zone: TimeZone = TimeZone.getDefault(),
    ): List<Trip> {
        if (stops.size < 2) return emptyList()
        val groups = mutableListOf<MutableList<FuelStop>>()
        for (s in stops) {
            val g = groups.lastOrNull()
            val close = g != null && dayIndex(s.startMs, zone) - dayIndex(g.last().startMs, zone) <= closeDays
            if (close && g != null) g += s else groups += mutableListOf(s)
        }
        return groups.filter { it.size >= 2 }.mapNotNull { g ->
            val total = g.sumOf { it.amountPaise }
            // Two tiny top-ups aren't a trip.
            if (typicalFillPaise > 0 && total < typicalFillPaise * MIN_TRIP_FILL_FRACTION) return@mapNotNull null
            Trip(
                startMs = g.first().startMs,
                endMs = g.last().endMs,
                fuelPaise = total,
                stops = g.size,
                payments = g.flatMap { it.payments },
                sourceKeys = g.flatMap { it.sourceKeys }.sorted(),
                differentPumps = g.flatMap { it.merchants }.distinct().size > 1,
            )
        }
    }

    private fun withSupport(
        trip: Trip,
        tolls: List<TransactionEntity>,
        stays: List<TransactionEntity>,
        dining: List<TransactionEntity>,
        zone: TimeZone,
    ): Trip {
        val from = dayIndex(trip.startMs, zone) - 1
        val to = dayIndex(trip.endMs, zone) + 1
        fun inWindow(tx: TransactionEntity) = dayIndex(tx.occurredAt, zone) in from..to
        val homeDining = dining.filterNot { inWindow(it) }.map { merchantOf(it) }.toSet()
        return trip.copy(
            tolls = tolls.count { inWindow(it) },
            stays = stays.count { inWindow(it) },
            // Dining somewhere not used outside the trip window = likely eating away from home.
            diningAway = dining.count { inWindow(it) && merchantOf(it) !in homeDining },
        )
    }

    private fun fuelTripInsight(
        debits: List<TransactionEntity>,
        trips: List<Trip>,
        lastStart: Long,
        thisStart: Long,
        thisEnd: Long,
    ): Insight? {
        val fuel = debits.filter { isFuel(it) }
        val thisFuel = fuel.filter { it.occurredAt in thisStart until thisEnd }.sumOf { it.amountPaise }
        val lastFuel = fuel.filter { it.occurredAt in lastStart until thisStart }.sumOf { it.amountPaise }
        val delta = thisFuel - lastFuel
        if (delta < MIN_FUEL_INCREASE_PAISE || delta < lastFuel * 0.15) return null
        fun paidIn(t: Trip, from: Long, to: Long) = t.payments.filter { it.first in from until to }.sumOf { it.second }
        // A trip belongs to the month where most of its fuel was paid (ties go to the later month),
        // so a trip across a month boundary is counted once.
        fun owner(t: Trip): Int {
            val inThis = paidIn(t, thisStart, thisEnd)
            val inLast = paidIn(t, lastStart, thisStart)
            return when {
                inThis == 0L && inLast == 0L -> -1
                inThis >= inLast -> 0
                else -> 1
            }
        }
        val thisTrips = trips.filter { owner(it) == 0 }
        val lastTrips = trips.count { owner(it) == 1 }
        if (thisTrips.isEmpty() || thisTrips.size <= lastTrips) return null
        val extraTrips = thisTrips.size - lastTrips
        val explained = thisTrips.map { paidIn(it, thisStart, thisEnd) }.sortedDescending().take(extraTrips).sum()
        if (explained < delta * TRIP_EXPLAINS_FRACTION) return null
        return Insight(
            kind = InsightKind.FUEL_TRIPS,
            categoryKey = SpendCategory.FUEL.name,
            categoryLabel = SpendCategory.FUEL.label,
            deltaPaise = delta,
            trips = thisTrips,
            lastMonthTrips = lastTrips,
            tripSpendPaise = thisTrips.sumOf { paidIn(it, thisStart, thisEnd) },
        )
    }

    // ---- Category patterns -------------------------------------------------------------

    private fun categoryInsight(
        key: String,
        thisTxs: List<TransactionEntity>,
        lastTxs: List<TransactionEntity>,
        nowMs: Long,
        thisStart: Long,
        lastStart: Long,
    ): Insight? {
        val thisTotal = thisTxs.sumOf { it.amountPaise }
        val lastTotal = lastTxs.sumOf { it.amountPaise }
        val delta = thisTotal - lastTotal
        if (lastTotal <= 0 || delta <= 0 || delta < lastTotal * PATTERN_MIN_RISE_FRACTION) return null
        if (delta < 50_000L) return null
        val label = SpendCategory.displayLabel(key)

        // One-off: largest payment this month is unusual for the category and covers most of the rise.
        val largest = thisTxs.maxByOrNull { it.amountPaise }
        if (largest != null && thisTxs.size >= 1) {
            val others = (thisTxs.filter { it.id != largest.id } + lastTxs).map { it.amountPaise }
            val typical = medianLong(others)
            val lastMax = lastTxs.maxOfOrNull { it.amountPaise } ?: 0L
            if (typical != null && typical > 0 &&
                largest.amountPaise >= typical * ONE_OFF_MIN_VS_TYPICAL &&
                largest.amountPaise >= lastMax * 1.5 &&
                largest.amountPaise >= delta * ONE_OFF_MIN_SHARE
            ) {
                return Insight(
                    kind = InsightKind.ONE_OFF,
                    categoryKey = key,
                    categoryLabel = label,
                    deltaPaise = delta,
                    oneOff = Payment(largest.occurredAt, largest.amountPaise, largest.merchantRaw.ifBlank { largest.merchantKey }),
                )
            }
        }

        if (thisTxs.size < 3 || lastTxs.size < 3) return null
        // Scale last month's count to the days elapsed this month, so a partial month compares fairly.
        val elapsedDays = max(1.0, (min(nowMs, thisEndOf(thisStart)) - thisStart).toDouble() / DAY_MS)
        val lastDays = max(1.0, (thisStart - lastStart).toDouble() / DAY_MS)
        val thisRate = thisTxs.size / elapsedDays
        val lastRate = lastTxs.size / lastDays
        val thisAvg = thisTotal / thisTxs.size
        val lastAvg = lastTotal / lastTxs.size
        val base = Insight(
            kind = InsightKind.MORE_SMALL_ORDERS,
            categoryKey = key,
            categoryLabel = label,
            deltaPaise = delta,
            thisCount = thisTxs.size,
            lastCount = lastTxs.size,
            thisAvgPaise = thisAvg,
            lastAvgPaise = lastAvg,
        )
        return when {
            thisRate >= lastRate * 1.4 && thisAvg <= lastAvg * 0.85 -> base
            thisRate <= lastRate * 0.75 && thisAvg >= lastAvg * 1.4 -> base.copy(kind = InsightKind.FEWER_BIGGER_ORDERS)
            else -> null
        }
    }

    private fun thisEndOf(thisStart: Long): Long {
        val cal = Calendar.getInstance().apply { timeInMillis = thisStart; add(Calendar.MONTH, 1) }
        return cal.timeInMillis
    }
}
