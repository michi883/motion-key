package dev.motionkey.ui

import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The shared visual vocabulary: one set of status colours, one primary button,
 * one way of drawing progress.
 *
 * Before this the screens each invented their own. Four different greens meant
 * "good", three different ambers meant "not yet", and the same idea — this class
 * has enough examples — was drawn as a bar on one screen, a percentage on
 * another and a sentence on a third. None of that is a bug, and all of it costs
 * the user a fresh read on every screen.
 */
object Ink {
    val Success = Color(0xFF1B7A3D)
    val SuccessTint = Color(0xFFDCF3E2)
    val Attention = Color(0xFF8C4A00)
    val AttentionTint = Color(0xFFFFF0D4)
    val Problem = Color(0xFFB3261E)
    val ProblemTint = Color(0xFFFBE0DE)
    val Neutral = Color(0xFF546E7A)
    val NeutralTint = Color(0xFFECEFF1)
    val Recording = Color(0xFFD32F2F)
    val Primary = Color(0xFF00695C)
}

/**
 * One accent colour for the whole app.
 *
 * Without this the screens ran on Material's stock purple while the two
 * screen-level buttons ("Start gesture control", "Build model") were the teal
 * this app actually uses — so a single screen could show a green status card, a
 * purple in-card button and a teal primary button, three accents competing for
 * the same glance. Everything derives from [Ink.Primary] now, and the status
 * tints stay the only other colour on screen.
 */
private val MotionKeyColors = lightColorScheme(
    primary = Ink.Primary,
    onPrimary = Color.White,
    primaryContainer = Ink.SuccessTint,
    onPrimaryContainer = Color(0xFF06251F),
    secondary = Color(0xFF4A635E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCE8E1),
    onSecondaryContainer = Color(0xFF06201B),
    error = Ink.Problem,
    surfaceVariant = Color(0xFFE9EFEC),
    onSurfaceVariant = Color(0xFF3F4946),
)

/** Material, with MotionKey's one accent. */
@Composable
fun MotionKeyTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = MotionKeyColors, content = content)
}

/**
 * How a status reads at a glance.
 *
 * Every tone carries a glyph as well as a colour, because colour alone is not a
 * status anyone can rely on — and the app's two most important states ("ready"
 * and "needs work") differ by exactly one hue otherwise.
 */
enum class StatusTone(val glyph: String, val color: Color, val tint: Color) {
    READY("✓", Ink.Success, Ink.SuccessTint),
    ATTENTION("!", Ink.Attention, Ink.AttentionTint),
    PROBLEM("✕", Ink.Problem, Ink.ProblemTint),
    NEUTRAL("·", Ink.Neutral, Ink.NeutralTint),
}

/** A short status, as a glyph and two or three words. Never a sentence. */
@Composable
fun StatusChip(text: String, tone: StatusTone, modifier: Modifier = Modifier) {
    Row(
        modifier
            .background(tone.tint, RoundedCornerShape(9.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tone.glyph,
            color = tone.color,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text,
            color = tone.color,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/**
 * Example progress, as dots rather than a bar and a number.
 *
 * A bar answers "how far along" in the abstract; dots answer "how many more",
 * which is the only question anyone actually asks a gesture card. Above the
 * target the row stops growing and the count beside it carries the rest — a
 * fifteen-dot row is a texture, not a number.
 */
@Composable
fun ExampleDots(
    recorded: Int,
    target: Int,
    ready: Boolean,
    modifier: Modifier = Modifier,
) {
    val slots = target.coerceAtLeast(1)
    val filled = recorded.coerceIn(0, slots)
    Row(
        modifier.semantics {
            contentDescription = "$recorded of $target examples recorded"
        },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (i in 0 until slots) {
            Box(
                Modifier
                    .size(9.dp)
                    .background(
                        when {
                            i < filled && ready -> Ink.Success
                            i < filled -> Ink.Attention
                            else -> Color(0x33546E7A)
                        },
                        CircleShape,
                    )
            )
        }
    }
}

/**
 * The one visually dominant button on a screen.
 *
 * Full width, 56dp tall, and there is only ever one of them — the rule that
 * makes "what do I do here" answerable without reading anything else.
 */
@Composable
fun PrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    container: Color = Ink.Primary,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().height(56.dp),
        colors = ButtonDefaults.buttonColors(containerColor = container),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            color = Color.White,
        )
    }
}

/**
 * True when the phone has animations turned down or off.
 *
 * Read once per composition from the system's animator scale, which is what the
 * accessibility setting actually moves. The pulses, blinks and slides in this app
 * are all decoration on a state that is already stated in words, so honouring it
 * costs nothing and leaving it unhonoured is a screen that will not sit still for
 * someone who asked every screen to sit still.
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
}
