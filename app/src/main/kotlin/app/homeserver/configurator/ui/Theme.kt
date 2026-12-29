package app.homeserver.configurator.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object Palette {
    val good = Color(0xFF0AAC23)
    val warning = Color(0xFFD28E05)
    val critical = Color(0xFFEB6263)

    // Serie wykresów
    val percent = Color(0xFF338CED)
    val temperature = Color(0xFFE76624)
    val current = Color(0xFF0AAC23)
}

private val scheme = darkColorScheme(
    primary = Color(0xFF8FC3FF),
    onPrimary = Color(0xFF00315C),
    primaryContainer = Color(0xFF17456F),
    onPrimaryContainer = Color(0xFFD5E7FF),
    secondaryContainer = Color(0xFF2B3C4E),
    onSecondaryContainer = Color(0xFFD6E4F5),
    background = Color(0xFF191919),
    surface = Color(0xFF191919),
    onSurface = Color(0xFFEFEFEF),
    onSurfaceVariant = Color(0xFFB4B4B4),
    surfaceContainerLowest = Color(0xFF141414),
    surfaceContainerLow = Color(0xFF202020),
    surfaceContainer = Color(0xFF232323),
    surfaceContainerHigh = Color(0xFF2A2A2A),
    surfaceContainerHighest = Color(0xFF333333),
    outline = Color(0xFF7A7A7A),
    outlineVariant = Color(0xFF3C3C3C),
    error = Color(0xFFFF9C97),
)

/** Zawsze ciemny motyw: ekran telefonu-serwera świeci w szafce albo na ścianie. */
@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, content = content)
