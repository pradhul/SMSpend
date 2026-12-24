package app.smspend.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import app.smspend.domain.SpendCategory
import java.util.Locale

@Entity(
    tableName = "transactions",
    indices = [
        Index(value = ["smsId"], unique = true),
        Index(value = ["merchantKey"]),
        Index(value = ["occurredAt"]),
        Index(value = ["category"]),
        Index(value = ["dedupKey"]),
        Index(value = ["aiStatus"]),
        Index(value = ["type"]),
        Index(value = ["sourceKey"]),
        Index(value = ["statusTag"]),
        // Composite indexes for the hot range queries (v13).
        Index(value = ["category", "occurredAt"]),
        Index(value = ["type", "occurredAt"]),
        Index(value = ["amountPaise", "occurredAt"]),
        Index(value = ["merchantKey", "type"]),
    ],
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val smsId: Long,
    val amountPaise: Long,
    val merchantRaw: String,
    val merchantKey: String,
    val category: String = SpendCategory.OTHER.name,
    val occurredAt: Long,
    val bodySnippet: String,
    val sender: String,
    val dedupKey: String = "",
    /** User or UPI-app tag only (e.g. "Bike taxi", "house rent"). Never a system status. */
    val note: String = "",
    /** Batched-Gemini categorization state; PENDING rows carry a provisional rules category. */
    val aiStatus: String = AI_DONE,
    /** DEBIT (default) or CREDIT — inbound credits are stored separately from spends. */
    val type: String = TYPE_DEBIT,
    /**
     * System status separate from [note]: Failed · reversed, Card bill payment,
     * Possible duplicate, Paired · …, Went to RD, From own account.
     */
    val statusTag: String = "",
    /** Last-4 of card for itemized card spends; empty when unknown / not a card spend. */
    val cardLast4: String = "",
    /** Immutable identity for learning: always `sms:<smsId>`. */
    val sourceKey: String = "",
    /** How the SMS was read: [SOURCE_RULE] built-in parser, [SOURCE_TEMPLATE] learned template, [SOURCE_AI] Gemini. */
    val parseSource: String = SOURCE_RULE,
) {
    fun isAiFound(): Boolean = parseSource == SOURCE_AI

    fun isLearnedParse(): Boolean = parseSource == SOURCE_AI || parseSource == SOURCE_TEMPLATE

    fun isCredit(): Boolean = type.equals(TYPE_CREDIT, ignoreCase = true)

    fun isDebit(): Boolean = !isCredit()

    fun effectiveSourceKey(): String =
        sourceKey.ifBlank { "sms:$smsId" }

    /** Failed ATM reversals, card bill payments, and duplicates stay visible but skip totals. */
    fun countsTowardTotals(): Boolean {
        val s = statusTag.trim()
        if (s.isEmpty()) return true
        if (s.equals(SmsDebitParser.ATM_FAILED_NOTE, ignoreCase = true)) return false
        if (s.equals(SmsDebitParser.CARD_PAYMENT_NOTE, ignoreCase = true)) return false
        if (s.equals(GeminiCategorizer.DUPLICATE_NOTE, ignoreCase = true)) return false
        return true
    }

    fun isAtmFailed(): Boolean =
        statusTag.equals(SmsDebitParser.ATM_FAILED_NOTE, ignoreCase = true)

    fun isCardBillPaymentNote(): Boolean =
        statusTag.equals(SmsDebitParser.CARD_PAYMENT_NOTE, ignoreCase = true)

    fun isPossibleDuplicateNote(): Boolean =
        statusTag.equals(GeminiCategorizer.DUPLICATE_NOTE, ignoreCase = true)

    fun isCardSpend(): Boolean = cardLast4.isNotBlank()

    fun cardSpendLabel(): String? =
        when {
            cardLast4.isBlank() -> null
            cardLast4 == CARD_LAST4_UNKNOWN -> SmsDebitParser.CARD_SPEND_TAG_FALLBACK
            else -> "${SmsDebitParser.CARD_SPEND_TAG_PREFIX}$cardLast4"
        }

    /** User-authored tag for credit/debit netting. Status tags never participate. */
    fun userTagOrNull(): String? = userTags().firstOrNull()

    /**
     * All user-authored tags, stored comma-separated in [note].
     * System status values never appear here.
     */
    fun userTags(): List<String> {
        val n = note.trim()
        if (n.isEmpty()) return emptyList()
        if (isSystemStatusTag(n)) return emptyList()
        return n.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isSystemStatusTag(it) }
    }

    companion object {
        const val AI_PENDING = "PENDING"
        const val AI_DONE = "DONE"
        const val AI_SKIPPED = "SKIPPED"

        const val TYPE_DEBIT = "DEBIT"
        const val TYPE_CREDIT = "CREDIT"

        const val SOURCE_RULE = "RULE"
        const val SOURCE_TEMPLATE = "TEMPLATE"
        const val SOURCE_AI = "AI"

        /** Sentinel when card spend is detected but last-4 is missing. */
        const val CARD_LAST4_UNKNOWN = "?"

        fun sourceKeyForSms(smsId: Long): String = "sms:$smsId"

        fun isSystemStatusTag(value: String): Boolean {
            val n = value.trim()
            if (n.isEmpty()) return false
            if (n.equals(SmsDebitParser.ATM_FAILED_NOTE, ignoreCase = true)) return true
            if (n.equals(SmsDebitParser.CARD_PAYMENT_NOTE, ignoreCase = true)) return true
            if (n.equals(GeminiCategorizer.DUPLICATE_NOTE, ignoreCase = true)) return true
            if (n.equals(SmsDebitParser.SELF_RD_WENT_NOTE, ignoreCase = true)) return true
            if (n.equals(SmsDebitParser.SELF_RD_FROM_NOTE, ignoreCase = true)) return true
            if (n.startsWith("Paired ·", ignoreCase = true)) return true
            if (n.equals(SmsDebitParser.CARD_SPEND_TAG_FALLBACK, ignoreCase = true)) return true
            if (n.startsWith(SmsDebitParser.CARD_SPEND_TAG_PREFIX, ignoreCase = true)) return true
            return false
        }

        fun normalizeUserTag(tag: String): String =
            tag.trim().lowercase(Locale.US).replace(Regex("""\s+"""), " ")

        /**
         * Split a legacy combined note into user tag / status / card last-4.
         * Used by Room migration and one-time backfill.
         */
        fun splitLegacyNote(legacy: String): Triple<String, String, String> {
            val n = legacy.trim()
            if (n.isEmpty()) return Triple("", "", "")
            if (n.equals(SmsDebitParser.ATM_FAILED_NOTE, ignoreCase = true) ||
                n.equals(SmsDebitParser.CARD_PAYMENT_NOTE, ignoreCase = true) ||
                n.equals(GeminiCategorizer.DUPLICATE_NOTE, ignoreCase = true) ||
                n.equals(SmsDebitParser.SELF_RD_WENT_NOTE, ignoreCase = true) ||
                n.equals(SmsDebitParser.SELF_RD_FROM_NOTE, ignoreCase = true) ||
                n.startsWith("Paired ·", ignoreCase = true)
            ) {
                return Triple("", n, "")
            }
            if (n.equals(SmsDebitParser.CARD_SPEND_TAG_FALLBACK, ignoreCase = true)) {
                return Triple("", "", CARD_LAST4_UNKNOWN)
            }
            if (n.startsWith(SmsDebitParser.CARD_SPEND_TAG_PREFIX, ignoreCase = true)) {
                val last4 = n.removePrefix(SmsDebitParser.CARD_SPEND_TAG_PREFIX)
                    .removePrefix(SmsDebitParser.CARD_SPEND_TAG_PREFIX.lowercase(Locale.US))
                    .trim()
                return Triple("", "", last4.ifBlank { CARD_LAST4_UNKNOWN })
            }
            return Triple(n, "", "")
        }
    }
}

/**
 * Persisted user decision about a duplicate pair, keyed by sorted immutable source keys.
 */
@Entity(tableName = "duplicate_decisions")
data class DuplicateDecisionEntity(
    @PrimaryKey val pairKey: String,
    /** NOT_DUPLICATE or DUPLICATE */
    val decision: String,
    val decidedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val NOT_DUPLICATE = "NOT_DUPLICATE"
        const val DUPLICATE = "DUPLICATE"

        fun pairKeyFor(a: TransactionEntity, b: TransactionEntity): String {
            val ka = a.effectiveSourceKey()
            val kb = b.effectiveSourceKey()
            return listOf(ka, kb).sorted().joinToString("|")
        }

        fun pairKeyForSources(a: String, b: String): String =
            listOf(a, b).sorted().joinToString("|")
    }
}

/**
 * Typed per-transaction learning. Multiple decision types can coexist for one source.
 */
@Entity(
    tableName = "learned_tx_decisions",
    primaryKeys = ["sourceKey", "decisionType"],
    indices = [Index(value = ["decisionType", "decision"])],
)
data class LearnedTxDecisionEntity(
    val sourceKey: String,
    /** CARD_BILL | SELF_TRANSFER | REMOVED_DUPLICATE */
    val decisionType: String,
    /** YES | NO */
    val decision: String,
    val decidedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val TYPE_CARD_BILL = "CARD_BILL"
        const val TYPE_SELF_TRANSFER = "SELF_TRANSFER"
        const val TYPE_REMOVED_DUPLICATE = "REMOVED_DUPLICATE"

        const val YES = "YES"
        const val NO = "NO"

        fun sourceKeyFor(tx: TransactionEntity): String = tx.effectiveSourceKey()
    }
}

/**
 * Exact debit↔credit self-transfer pair identity so unpairing is atomic and durable.
 */
@Entity(tableName = "self_transfer_pairs")
data class SelfTransferPairEntity(
    @PrimaryKey val pairKey: String,
    val debitSourceKey: String,
    val creditSourceKey: String,
    /** PAIRED or UNPAIRED */
    val decision: String,
    val decidedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val PAIRED = "PAIRED"
        const val UNPAIRED = "UNPAIRED"

        fun pairKeyFor(debitSource: String, creditSource: String): String =
            listOf(debitSource, creditSource).sorted().joinToString("|")
    }
}

@Entity(tableName = "merchant_memory")
data class MerchantMemoryEntity(
    @PrimaryKey val merchantKey: String,
    val category: String,
    val displayName: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "sync_meta")
data class SyncMetaEntity(
    @PrimaryKey val id: Int = 1,
    val lastSmsDateMs: Long = 0L,
    val lastSyncAtMs: Long = 0L,
)

@Entity(tableName = "category_icons")
data class CategoryIconEntity(
    @PrimaryKey val categoryKey: String,
    val iconName: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "recurring_merchants")
data class RecurringMerchantEntity(
    @PrimaryKey val merchantKey: String,
    val displayName: String,
    val medianPaise: Long,
    val cadenceDays: Int,
    val lastOccurredAt: Long,
    val nextExpectedAt: Long,
)

@Entity(
    tableName = "parse_rules",
    indices = [
        Index(value = ["senderKey"]),
    ],
)
data class ParseRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val senderKey: String,
    val kind: String,
    val pattern: String,
    val sampleSnippet: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** SMS a learned template was derived from (0 for user / legacy rules). */
    val sourceSmsId: Long = 0L,
) {
    companion object {
        const val KIND_IGNORE_SMS = "IGNORE_SMS"
        const val KIND_IGNORE_REGEX = "IGNORE_REGEX"
        const val KIND_AMOUNT_REGEX = "AMOUNT_REGEX"
        /** Gemini-proposed, locally validated regex with (?<amount>) / (?<payee>) groups. */
        const val KIND_TEMPLATE_DEBIT = "TEMPLATE_DEBIT"
        const val KIND_TEMPLATE_CREDIT = "TEMPLATE_CREDIT"
    }
}

/** Cached Gemini triage verdict so an SMS is never sent twice. */
@Entity(
    tableName = "ai_sms_verdicts",
    indices = [Index(value = ["senderKey"])],
)
data class AiSmsVerdictEntity(
    @PrimaryKey val smsId: Long,
    val senderKey: String,
    /** DEBIT | CREDIT | NOT_TXN */
    val kind: String,
    val amountPaise: Long = 0L,
    val model: String = "",
    val bodySnippet: String = "",
    val at: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "category_notes",
    indices = [
        Index(value = ["categoryKey", "monthStartMs"]),
    ],
)
data class CategoryNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val categoryKey: String,
    val monthStartMs: Long,
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "category_corrections",
    indices = [
        Index(value = ["correctedAt"]),
        Index(value = ["merchantKey"]),
    ],
)
data class CategoryCorrectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val merchantKey: String,
    val merchantRaw: String,
    val bodySnippet: String,
    val fromCategory: String,
    val toCategory: String,
    val correctedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "upi_events",
    indices = [
        Index(value = ["postedAt"]),
        Index(value = ["amountPaise", "postedAt"]),
    ],
)
data class UpiEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val amountPaise: Long,
    val payee: String,
    val note: String,
    val postedAt: Long,
)

/**
 * The user's answer to "Was this a trip?" on Trends, with the features of the candidate
 * at the time of answering so later detection can learn from it. Stays on the phone.
 *
 * Identity: [sourceKeys] are the immutable `sms:<id>` keys of the fuel payments, so an
 * answer survives rescans (which may recreate rows with new ids). Dates are a fallback
 * match when payments were merged or the trip grew.
 */
@Entity(tableName = "trip_answers")
data class TripAnswerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** YES, NO or DISMISSED. */
    val answer: String,
    /** Optional short name the user gave a confirmed trip. */
    val name: String = "",
    /** Comma-separated sorted source keys of the fuel payments. */
    val sourceKeys: String,
    val startMs: Long,
    val endMs: Long,
    val sameDay: Boolean,
    val differentPumps: Boolean,
    val stops: Int,
    val fuelPaise: Long,
    val typicalFillPaise: Long,
    /** Largest gap in days between consecutive stops of the trip. */
    val maxGapDays: Int,
    /** The user's usual gap between fills in days, or -1 when unknown. */
    val usualGapDays: Double,
    val tolls: Int,
    val stays: Int,
    val meals: Int,
    val answeredAt: Long = System.currentTimeMillis(),
) {
    fun sourceKeySet(): Set<String> =
        sourceKeys.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    companion object {
        const val YES = "YES"
        const val NO = "NO"
        const val DISMISSED = "DISMISSED"
    }
}
