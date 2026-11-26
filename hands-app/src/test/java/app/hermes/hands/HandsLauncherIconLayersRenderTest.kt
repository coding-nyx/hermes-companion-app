package app.hermes.hands

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.content.ContextCompat
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Writes each adaptive-icon layer at 432 px (108 dp at 4x) for launcher-mask review. Captures only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HandsLauncherIconLayersRenderTest {
    @Test fun writeLayers() {
        val context = RuntimeEnvironment.getApplication()
        mapOf("background" to R.drawable.ic_hands_background, "foreground" to R.drawable.ic_hands_foreground,
            "monochrome" to R.drawable.ic_hands_monochrome,
            "r2-background" to R.drawable.r2_proposal_hands_background, "r2-foreground" to R.drawable.r2_proposal_hands_foreground,
            "r2-monochrome" to R.drawable.r2_proposal_hands_monochrome).forEach { (name, id) ->
            val bitmap = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
            ContextCompat.getDrawable(context, id)!!.apply { setBounds(0, 0, 432, 432) }.draw(Canvas(bitmap))
            File("build/reports/launcher-icon/hands-$name.png").apply { parentFile?.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
