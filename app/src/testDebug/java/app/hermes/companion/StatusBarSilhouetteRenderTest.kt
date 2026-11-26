package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import androidx.core.content.ContextCompat
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws the notification small icon the way the status bar does (24 dp, tinted white, on a dark bar), at 3x and 1x.
 * Every Companion setSmallIcon uses [app.hermes.companion.design.R.drawable.ic_stat_companion]. Captures only,
 * plus a check that the silhouette keeps its 2 dp margin and is not a solid block.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StatusBarSilhouetteRenderTest {
    private fun draw(id: Int, px: Int): Bitmap {
        val context = RuntimeEnvironment.getApplication()
        val bar = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.rgb(17, 17, 16)) }
        ContextCompat.getDrawable(context, id)!!.mutate().apply {
            colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            setBounds(0, 0, px, px)
        }.draw(Canvas(bar))
        return bar
    }

    @Test fun silhouetteAtStatusBarSizes() {
        val icons = mapOf("companion" to app.hermes.companion.design.R.drawable.ic_stat_companion)
        icons.forEach { (name, id) ->
            listOf(3 to 72, 1 to 24).forEach { (scale, px) ->
                val bitmap = draw(id, px)
                File("build/reports/status-bar/$name-${scale}x.png").apply { parentFile?.mkdirs() }
                    .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                if (scale == 3) {
                    val lit = (0 until px).flatMap { y -> (0 until px).map { x -> x to y } }
                        .filter { (x, y) -> Color.red(bitmap.getPixel(x, y)) > 128 }
                    val margin = 2 * scale
                    assertTrue("$name is blank", lit.isNotEmpty())
                    assertTrue("$name leaves its 2 dp margin", lit.all { (x, y) -> x >= margin - 1 && x < px - margin + 1 && y >= margin - 1 && y < px - margin + 1 })
                    assertTrue("$name is not a solid block", lit.size < px * px * 0.6)
                }
                bitmap.recycle()
            }
        }
    }
}
