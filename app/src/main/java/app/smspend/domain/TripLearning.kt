package app.smspend.domain

import app.smspend.domain.SpendInsights.TripAnswer
import app.smspend.domain.SpendInsights.TripVerdict

/**
 * Learns from the user's Yes/No trip answers with a few small, bounded switches.
 * Deterministic and explainable; with no answers every switch is off, which is exactly
 * the behaviour before trip confirmation existed.
 *
 * Switches (each needs a clear majority of at least [MIN_EVIDENCE] answers of one kind):
 *  - countSameDay: unconfirmed same-day candidates count as trips when same-day Yes ≥ 2 and
 *    Yes > No.
 *  - countSameDayWithSupport: same-day candidates that also have a toll/hotel/meal nearby count
 *    after a single same-day Yes, unless same-day No answers are at least as many.
 *  - countFrequentSmall: clusters of a frequent small-amount filler without support count when
 *    Yes on such clusters… (approximated by multi-day Yes ≥ 2 and Yes > No).
 *  - widenClusters: fills up to one day further apart may form a trip when multi-day Yes ≥ 2
 *    and Yes > No.
 *  - strictClusters: multi-day trips are only counted when confirmed or backed by a toll/hotel/
 *    meal when multi-day No ≥ 3 and No ≥ 2 × Yes.
 *
 * Limits: no single answer can turn on strictClusters or countSameDay; the effects are bounded
 * (one extra day of gap, same-day/frequent-small candidates only), so it can never flag
 * everything. Confirmed trips always count and rejected ones never do, whatever was learned.
 */
object TripLearning {
    const val MIN_EVIDENCE = 2
    const val STRICT_MIN_NO = 3

    data class Model(
        val multiYes: Int = 0,
        val multiNo: Int = 0,
        val sameDayYes: Int = 0,
        val sameDayNo: Int = 0,
    ) {
        val countSameDay: Boolean get() = sameDayYes >= MIN_EVIDENCE && sameDayYes > sameDayNo
        val countSameDayWithSupport: Boolean get() = sameDayYes >= 1 && sameDayYes > sameDayNo
        val countFrequentSmall: Boolean get() = multiYes >= MIN_EVIDENCE && multiYes > multiNo
        val widenClusters: Boolean get() = multiYes >= MIN_EVIDENCE && multiYes > multiNo
        val strictClusters: Boolean get() = multiNo >= STRICT_MIN_NO && multiNo >= 2 * multiYes
    }

    /** Only Yes/No answers teach; dismissed questions don't. */
    fun model(answers: List<TripAnswer>): Model {
        // One answer per stored row; later changes overwrite the row, so no duplicates.
        val yesNo = answers.filter { it.verdict == TripVerdict.YES || it.verdict == TripVerdict.NO }
        return Model(
            multiYes = yesNo.count { !it.sameDay && it.verdict == TripVerdict.YES },
            multiNo = yesNo.count { !it.sameDay && it.verdict == TripVerdict.NO },
            sameDayYes = yesNo.count { it.sameDay && it.verdict == TripVerdict.YES },
            sameDayNo = yesNo.count { it.sameDay && it.verdict == TripVerdict.NO },
        )
    }
}
