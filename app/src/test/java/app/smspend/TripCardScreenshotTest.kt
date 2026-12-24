package app.smspend

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import app.smspend.data.TripAnswerEntity
import app.smspend.data.TripAnswerRow
import app.smspend.domain.SpendInsights
import app.smspend.ui.TripAnswersCard
import app.smspend.ui.TripQuestionCard
import app.smspend.ui.theme.Paper
import app.smspend.ui.theme.SmSpendTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/** Renders the trip question and answers cards to a PNG (test data only). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi", application = android.app.Application::class)
class TripCardScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun at(d: Int, h: Int) = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
        clear(); set(2026, 11, d, h, 0)
    }.timeInMillis

    @Test
    fun renderTripCards() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
        val trip = SpendInsights.Trip(
            startMs = at(5, 9), endMs = at(6, 18), fuelPaise = 3100_00, stops = 2, tolls = 1,
        )
        val answers = listOf(
            TripAnswerRow(1, TripAnswerEntity.YES, "Goa ride", at(5, 9), at(6, 18), 2, 3100_00, 1, 0, 0, false, 1),
            TripAnswerRow(2, TripAnswerEntity.NO, "", at(12, 9), at(13, 9), 2, 2400_00, 0, 0, 0, false, 2),
        )
        compose.setContent {
            SmSpendTheme {
                Column(
                    modifier = Modifier.background(Paper).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TripQuestionCard(trip, null, {}, {}, {}, {}, {})
                    TripQuestionCard(trip.copy(sameDay = true, differentPumps = true, startMs = at(6, 7)), null, {}, {}, {}, {}, {})
                    TripQuestionCard(null, 1L, {}, {}, {}, {}, {})
                    TripAnswersCard(answers, { _, _, _ -> }, {})
                }
            }
        }
        val bmp = compose.onRoot().captureToImage().asAndroidBitmap()
        val out = File("/workspace/smspend-apk/trip-cards-1.5.0.png")
        out.parentFile?.mkdirs()
        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
