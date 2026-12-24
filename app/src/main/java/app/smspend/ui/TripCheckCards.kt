package app.smspend.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.smspend.R
import app.smspend.data.TripAnswerEntity
import app.smspend.data.TripAnswerRow
import app.smspend.domain.SpendInsightText
import app.smspend.domain.SpendInsights
import app.smspend.ui.theme.Ink
import app.smspend.ui.theme.Line
import app.smspend.ui.theme.MintDeep
import app.smspend.ui.theme.Mute
import app.smspend.ui.theme.PaperRaised
import app.smspend.util.paiseToCompactRupees

@Composable
private fun tripEvidence(stops: Int, fuelPaise: Long, tolls: Int, stays: Int, meals: Int, sameDay: Boolean): String {
    val parts = mutableListOf<String>()
    parts += if (sameDay) {
        pluralStringResource(R.plurals.trip_evidence_fills_same_day, stops, stops)
    } else {
        pluralStringResource(R.plurals.trip_evidence_stops, stops, stops)
    }
    parts += stringResource(R.string.trip_evidence_fuel, fuelPaise.paiseToCompactRupees())
    if (tolls > 0) parts += pluralStringResource(R.plurals.trip_evidence_tolls, tolls, tolls)
    if (stays > 0) parts += pluralStringResource(R.plurals.trip_evidence_stays, stays, stays)
    if (meals > 0) parts += pluralStringResource(R.plurals.trip_evidence_meals, meals, meals)
    return parts.joinToString(" · ")
}

@Composable
private fun Modifier.tripCard(): Modifier = this
    .fillMaxWidth()
    .clip(RoundedCornerShape(18.dp))
    .background(PaperRaised)
    .border(1.dp, Line, RoundedCornerShape(18.dp))
    .padding(14.dp)

/** "Were you on a trip around 5-6 Dec?" with Yes / No / Not now, or the optional naming step. */
@Composable
internal fun TripQuestionCard(
    question: SpendInsights.Trip?,
    namingAnswerId: Long?,
    onYes: () -> Unit,
    onNo: () -> Unit,
    onDismiss: () -> Unit,
    onSaveName: (String) -> Unit,
    onSkipName: () -> Unit,
) {
    if (namingAnswerId != null) {
        var name by rememberSaveable(namingAnswerId) { mutableStateOf("") }
        Column(modifier = Modifier.tripCard()) {
            Text(
                stringResource(R.string.trip_name_title),
                style = MaterialTheme.typography.titleSmall,
                color = Ink,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(SpendInsightText.MAX_TRIP_NAME_CHARS) },
                singleLine = true,
                label = { Text(stringResource(R.string.trip_name_hint)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onSkipName) { Text(stringResource(R.string.trip_name_skip), color = Mute) }
                TextButton(onClick = { onSaveName(name) }, enabled = name.isNotBlank()) {
                    Text(stringResource(R.string.trip_name_save), color = MintDeep)
                }
            }
        }
        return
    }
    val q = question ?: return
    val dates = SpendInsightText.dateRange(q.startMs, q.endMs)
    Column(modifier = Modifier.tripCard()) {
        Text(
            stringResource(R.string.trip_check_label),
            style = MaterialTheme.typography.labelMedium,
            color = Mute,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(if (q.sameDay) R.string.trip_question_same_day else R.string.trip_question, dates),
            style = MaterialTheme.typography.titleSmall,
            color = Ink,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(2.dp))
        Text(
            tripEvidence(q.stops, q.fuelPaise, q.tolls, q.stays, q.diningAway, q.sameDay),
            style = MaterialTheme.typography.bodyMedium,
            color = Mute,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onYes,
                colors = ButtonDefaults.buttonColors(containerColor = MintDeep),
                shape = RoundedCornerShape(12.dp),
            ) { Text(stringResource(R.string.trip_yes)) }
            OutlinedButton(onClick = onNo, shape = RoundedCornerShape(12.dp)) {
                Text(stringResource(R.string.trip_no), color = Ink)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.trip_not_now), color = Mute) }
        }
    }
}

/** Past answers, each changeable: Yes / No, rename, or forget (so it can be asked again). */
@Composable
internal fun TripAnswersCard(
    answers: List<TripAnswerRow>,
    onChange: (id: Long, answer: String, name: String) -> Unit,
    onForget: (id: Long) -> Unit,
) {
    if (answers.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<Long?>(null) }
    Column(modifier = Modifier.tripCard()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(R.string.trip_answers_title, answers.size),
                style = MaterialTheme.typography.labelMedium,
                color = Mute,
                modifier = Modifier.semantics { heading() },
            )
            TextButton(onClick = { expanded = !expanded }) {
                Text(stringResource(if (expanded) R.string.trip_answers_hide else R.string.trip_answers_show), color = MintDeep)
            }
        }
        if (!expanded) {
            Text(stringResource(R.string.trip_answers_hint), style = MaterialTheme.typography.bodySmall, color = Mute)
            return@Column
        }
        answers.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(color = Line, modifier = Modifier.padding(vertical = 6.dp))
            val dates = SpendInsightText.dateRange(row.startMs, row.endMs)
            val status = when (row.answer) {
                TripAnswerEntity.YES -> stringResource(R.string.trip_answer_yes)
                TripAnswerEntity.NO -> stringResource(R.string.trip_answer_no)
                else -> stringResource(R.string.trip_answer_skipped)
            }
            Column {
                Text(
                    if (row.name.isNotBlank()) stringResource(R.string.trip_answer_named, dates, row.name) else dates,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Ink,
                )
                Text(
                    status + " · " + tripEvidence(row.stops, row.fuelPaise, row.tolls, row.stays, row.meals, row.sameDay),
                    style = MaterialTheme.typography.bodySmall,
                    color = Mute,
                )
                if (editingId == row.id) {
                    var name by remember(row.id) { mutableStateOf(row.name) }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { onChange(row.id, TripAnswerEntity.YES, row.name); editingId = null }) {
                            Text(stringResource(R.string.trip_mark_yes), color = MintDeep)
                        }
                        TextButton(onClick = { onChange(row.id, TripAnswerEntity.NO, ""); editingId = null }) {
                            Text(stringResource(R.string.trip_mark_no), color = Ink)
                        }
                        TextButton(onClick = { onForget(row.id); editingId = null }) {
                            Text(stringResource(R.string.trip_forget), color = Mute)
                        }
                    }
                    if (row.answer == TripAnswerEntity.YES) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(SpendInsightText.MAX_TRIP_NAME_CHARS) },
                            singleLine = true,
                            label = { Text(stringResource(R.string.trip_name_hint)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { editingId = null }) { Text(stringResource(R.string.trip_cancel), color = Mute) }
                            TextButton(onClick = { onChange(row.id, TripAnswerEntity.YES, name); editingId = null }) {
                                Text(stringResource(R.string.trip_name_save), color = MintDeep)
                            }
                        }
                    }
                } else {
                    TextButton(onClick = { editingId = row.id }) {
                        Text(stringResource(R.string.trip_change), color = MintDeep)
                    }
                }
            }
        }
    }
}
