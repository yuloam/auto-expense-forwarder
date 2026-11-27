package io.openbot.autoexpense.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val light = lightColorScheme(
    primary = Color(0xFF0D9488), onPrimary = Color.White, primaryContainer = Color(0xFFECFDF5),
    onPrimaryContainer = Color(0xFF0F766E), background = Color(0xFFF4F6F9), surface = Color.White,
    surfaceVariant = Color(0xFFF1F5F9), onSurface = Color(0xFF0F172A), onSurfaceVariant = Color(0xFF5C6B81),
    outline = Color(0xFFBBC6D4), outlineVariant = Color(0xFFE5EAF1),
    tertiary = Color(0xFFD97706), tertiaryContainer = Color(0xFFFEF3C7), onTertiaryContainer = Color(0xFF8C4307),
    error = Color(0xFFDC2626), errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFFA91C28)
)
private val dark = darkColorScheme(
    primary = Color(0xFF2DD4BF), onPrimary = Color(0xFF073631), primaryContainer = Color(0xFF112E2B),
    onPrimaryContainer = Color(0xFF77E2D4), background = Color(0xFF0B0F14), surface = Color(0xFF141B24),
    surfaceVariant = Color(0xFF1B2633), onSurface = Color(0xFFF1F5F9), onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF435267), outlineVariant = Color(0xFF222E3D),
    tertiary = Color(0xFFF59E0B), tertiaryContainer = Color(0xFF2D220B), onTertiaryContainer = Color(0xFFFCD889),
    error = Color(0xFFF87171), errorContainer = Color(0xFF2E1417), onErrorContainer = Color(0xFFFDAFB4)
)

private val LocalExpenseDark = staticCompositionLocalOf { false }

@Composable
internal fun ExpenseTheme(content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalExpenseDark provides systemDark) {
        MaterialTheme(colorScheme = if (systemDark) dark else light, content = content)
    }
}

internal enum class Tone { BRAND, NEUTRAL, AMBER, ERROR, BLUE, VIOLET }

internal data class ToneColors(val foreground: Color, val background: Color)

@Composable
@ReadOnlyComposable
internal fun toneColors(tone: Tone): ToneColors {
    val colors = MaterialTheme.colorScheme
    val dark = LocalExpenseDark.current
    return when (tone) {
        Tone.BRAND -> ToneColors(colors.onPrimaryContainer, colors.primaryContainer)
        Tone.NEUTRAL -> ToneColors(colors.onSurfaceVariant, colors.surfaceVariant)
        Tone.AMBER -> ToneColors(colors.onTertiaryContainer, colors.tertiaryContainer)
        Tone.ERROR -> ToneColors(colors.onErrorContainer, colors.errorContainer)
        Tone.BLUE -> if (dark) ToneColors(Color(0xFF95C5FF), Color(0xFF172D48))
            else ToneColors(Color(0xFF275EAC), Color(0xFFEDF5FF))
        Tone.VIOLET -> if (dark) ToneColors(Color(0xFFC8B4F6), Color(0xFF2B2441))
            else ToneColors(Color(0xFF6848AF), Color(0xFFF3EDFD))
    }
}

internal enum class Glyph(description: String) {
    Refresh("M20 11A8 8 0 1 0 18 17M20 4V11H13"),
    Activity("M3 12H7L10 5L14 19L17 12H21"),
    Send("M21 3L9 15M21 3L16 21L9 15L3 10Z"),
    Clock("M12 3A9 9 0 1 1 12 21A9 9 0 1 1 12 3M12 7V12L15 14"),
    Shield("M12 3L20 6.5V11.5C20 16 16.5 19.5 12 21C7.5 19.5 4 16 4 11.5V6.5ZM8.5 12L11 14.5L15.5 10"),
    Check("M5 12L9.5 16.5L19 7"),
    Alert("M12 3L22 20H2ZM12 9V13M12 16V16.15"),
    Link("M10 13.8L14 9.8M8.1 15.7L6.6 17.2A3 3 0 0 1 2.4 13L7 8.4A3 3 0 0 1 11.2 8.4M12.8 15.5A3 3 0 0 0 17 15.5L21.5 11A3 3 0 0 0 17.3 6.8L15.4 8.7"),
    Key("M15.5 3A5.5 5.5 0 1 1 13 13.4L9 17.5H6.5V20H3V16.5L10.6 9A5.5 5.5 0 0 1 15.5 3ZM16 7H16.1"),
    Paste("M8 5H5V21H19V5H16M8 4H10Q10 2 12 2Q14 2 14 4H16V8H8ZM8 12H16M8 16H14"),
    Eye("M2 12S6 6 12 6S22 12 22 12S18 18 12 18S2 12 2 12ZM12 9.5A2.5 2.5 0 1 1 12 14.5A2.5 2.5 0 1 1 12 9.5"),
    EyeOff("M3 4L21 20M4 10L2 12S6 18 12 18Q14 18 16 17M8 7Q10 6 12 6C18 6 22 12 22 12L20 14"),
    Arrow("M9 6L15 12L9 18"),
    Chevron("M5 9L12 16L19 9"),
    Layers("M12 3L21 8L12 13L3 8ZM3 12L12 17L21 12M3 16L12 21L21 16"),
    Window("M7 5H20V17M4 8H17V21H4ZM7 13H14"),
    Bell("M6 10A6 6 0 0 1 18 10V15L20 17H4L6 15ZM10 21H14"),
    Sms("M4 4H20V16H10L5 20V16H4ZM8 9H16M8 12H13"),
    Bank("M3 8L12 3L21 8ZM5 11V18M10 11V18M14 11V18M19 11V18M3 21H21"),
    Chat("M11 4C6 4 3 7 3 10Q3 13 6 15L5 18L9 16H11M15 8C19 8 21 10.5 21 14Q21 16.5 19 18L20 21L16 19C12 19 9 17 9 14S11 8 15 8ZM13 13H13.15M17 13H17.15"),
    Wallet("M3 7H20V20H3ZM3 7V5L17 3V7M20 11H14V16H20M16.5 13.5H16.6"),
    Battery("M3 7H19V17H3ZM21 10V14M11 9L8.5 13H12L10.5 15"),
    Lock("M5 11H19V21H5ZM8 11V7A4 4 0 1 1 16 7V11M12 15V17"),
    Receipt("M5 4L8 6L12 4L16 6L19 4V21L16 19L12 21L8 19L5 21ZM8 10H16M8 14H14");

    val vector by lazy {
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                pathData = PathParser().parsePathString(description).toNodes(),
                stroke = SolidColor(Color.Black), strokeLineWidth = 1.65f,
                strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
            )
            .build()
    }
}

@Composable
internal fun Symbol(glyph: Glyph, size: Int = 20, tint: Color = MaterialTheme.colorScheme.onSurface,
                    label: String? = null) {
    Icon(glyph.vector, contentDescription = label, modifier = Modifier.size(size.dp), tint = tint)
}

@Composable
internal fun IconTile(glyph: Glyph, tone: Tone, size: Int = 36) {
    val colors = toneColors(tone)
    Box(
        Modifier.size(size.dp).background(colors.background, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) { Symbol(glyph, if (size >= 34) 19 else 16, colors.foreground) }
}

@Composable
internal fun Pill(text: String, tone: Tone = Tone.NEUTRAL) {
    val colors = toneColors(tone)
    Text(
        text, Modifier.background(colors.background, CircleShape).padding(horizontal = 9.dp, vertical = 4.dp),
        color = colors.foreground, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold
    )
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().background(colors.surface, shape).border(0.75.dp, colors.outlineVariant, shape)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
internal fun PanelHeader(title: String, icon: Glyph, tone: Tone = Tone.BRAND, badge: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        IconTile(icon, tone)
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        badge()
    }
}

@Composable
internal fun ExpandLabel(label: String, expanded: Boolean, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = action)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelLarge)
        Symbol(if (expanded) Glyph.Chevron else Glyph.Arrow, 16, MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
