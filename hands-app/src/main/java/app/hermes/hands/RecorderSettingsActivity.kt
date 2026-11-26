package app.hermes.hands

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.hands.ui.GlassCard
import app.hermes.hands.ui.HandsTheme
import app.hermes.hands.ui.HandsType
import app.hermes.hands.ui.PageToolbar
import app.hermes.hands.ui.SectionHeader

/** Disabled stub while `:hands-recorder` is detached from app compilation. */
class RecorderSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HandsTheme {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(HandsTheme.colors.background)
                        .safeDrawingPadding()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PageToolbar("Hands", "RECORDER DISABLED")
                    GlassCard(padded = true) {
                        SectionHeader("Recorder disabled")
                        Text(
                            "On-device audio recording and transcription are disabled in this build.",
                            style = HandsType.Body,
                        )
                        ActionButton("Close", ::finish)
                    }
                }
            }
        }
    }
}
