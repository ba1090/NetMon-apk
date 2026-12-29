package net.netmonhome.sonda

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Colori del tema «Oceano» della pagina della sonda Python (config_web.py), chiaro e scuro. */
@Immutable
data class Palette(
    val bg: Color, val panel: Color, val ink: Color, val muted: Color, val line: Color, val field: Color,
    val accent: Color, val accentInk: Color, val hover: Color,
    val ok: Color, val warn: Color, val bad: Color, val off: Color,
    val bar: Color, val barInk: Color, val barMuted: Color, val barLine: Color, val barHover: Color, val barAccent: Color,
)

val LightPalette = Palette(
    bg = Color(0xFFF0F4F8), panel = Color.White, ink = Color(0xFF1C2430), muted = Color(0xFF5A6878),
    line = Color(0xFFD5DFE9), field = Color.White, accent = Color(0xFF174A72), accentInk = Color.White,
    hover = Color(0xFFE2ECF5), ok = Color(0xFF3E9A4A), warn = Color(0xFFD99A06), bad = Color(0xFFD1410C),
    off = Color(0xFFB4BEC9), bar = Color(0xFF0F3352), barInk = Color.White, barMuted = Color(0xFFB9CCDD),
    barLine = Color(0x4DFFFFFF), barHover = Color(0x1FFFFFFF), barAccent = Color(0xFF6FB2EA),
)

val DarkPalette = Palette(
    bg = Color(0xFF11161C), panel = Color(0xFF19212A), ink = Color(0xFFE6ECF2), muted = Color(0xFF9AA8B8),
    line = Color(0xFF2C3846), field = Color(0xFF1F2832), accent = Color(0xFF6FA8DC), accentInk = Color(0xFF0B1622),
    hover = Color(0xFF22303E), ok = Color(0xFF6CC070), warn = Color(0xFFF2C04A), bad = Color(0xFFFF7B47),
    off = Color(0xFF4A5664), bar = Color(0xFF0C2238), barInk = Color.White, barMuted = Color(0xFF93AAC0),
    barLine = Color(0x4DFFFFFF), barHover = Color(0x1FFFFFFF), barAccent = Color(0xFF6FB2EA),
)

val LocalPalette = staticCompositionLocalOf { LightPalette }

/** Colori della pagina della sonda in uso (chiari o scuri). */
val pal: Palette @Composable get() = LocalPalette.current

val Mono = FontFamily.Monospace

@Composable
fun SondaTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val p = if (dark) DarkPalette else LightPalette
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = p.accent, onPrimary = p.accentInk, primaryContainer = p.hover, onPrimaryContainer = p.ink,
        secondary = p.accent, onSecondary = p.accentInk,
        background = p.bg, onBackground = p.ink, surface = p.panel, onSurface = p.ink,
        surfaceVariant = p.hover, onSurfaceVariant = p.muted, surfaceContainerHighest = p.field,
        outline = p.line, outlineVariant = p.line, error = p.bad, onError = Color.White,
    )
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
        large = RoundedCornerShape(16.dp),
    )
    androidx.compose.runtime.CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
    }
}

// ---- icone a linea 24×24 delle sezioni, come nella pagina della sonda ----------------------------

private fun rect(x: Float, y: Float, w: Float, h: Float, r: Float) =
    "M${x + r} ${y}h${w - 2 * r}a$r $r 0 0 1 $r ${r}v${h - 2 * r}a$r $r 0 0 1 -$r ${r}h-${w - 2 * r}" +
        "a$r $r 0 0 1 -$r -${r}v-${h - 2 * r}a$r $r 0 0 1 $r -${r}z"

private fun circle(cx: Float, cy: Float, r: Float) = "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 -${2 * r} 0z"

private fun lineIcon(name: String, vararg d: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (p in d) addPath(PathParser().parsePathString(p).toNodes(), stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    }.build()

object SIcons {
    val status = lineIcon("stato", "M3 12h4l3-8 4 16 3-8h4")
    val server = lineIcon("server", rect(4f, 4f, 16f, 7f, 1.5f), rect(4f, 13f, 16f, 7f, 1.5f), "M8 7.5h.01M8 16.5h.01")
    val router = lineIcon("router", rect(3f, 13f, 18f, 7f, 2f), "M7 13 9 5M17 13l-2-8M7 16.5h.01M11 16.5h.01")
    val devices = lineIcon("dispositivi", rect(3f, 4f, 13f, 10f, 1.5f), rect(15f, 9f, 6f, 11f, 1.5f), "M6 18h7")
    val name = lineIcon("nome", "M4 4h7l9 9-7 7-9-9z", circle(8.5f, 8.5f, 1.3f))
    val system = lineIcon("sistema", rect(6f, 6f, 12f, 12f, 2f),
        "M10 2v4M14 2v4M10 18v4M14 18v4M2 10h4M2 14h4M18 10h4M18 14h4")
    val battery = lineIcon("batteria", rect(3f, 7f, 16f, 10f, 2f), "M22 11v2M7 10v4M11 10v4")
    val menu = lineIcon("menu", "M4 7h16M4 12h16M4 17h16")
    val wifi = lineIcon("wifi", "M2 9a15 15 0 0 1 20 0M5 12.5a10 10 0 0 1 14 0M8.5 16a5 5 0 0 1 7 0M12 19.5h.01")
    val eye = lineIcon("mostra", "M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z", circle(12f, 12f, 3f))
    val eyeOff = lineIcon("nascondi", "M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z", circle(12f, 12f, 3f), "M4 4l16 16")
}

/** Logo di NetMon (LOGO_SVG della pagina della sonda). */
val Logo: ImageVector = ImageVector.Builder("logo", 64.dp, 64.dp, 64f, 64f).apply {
    fun path(d: String) = PathParser().parsePathString(d).toNodes()
    val blue = SolidColor(Color(0xFF174A72))
    val white = SolidColor(Color.White)
    addPath(path(rect(0f, 0f, 64f, 64f, 14f)), fill = blue)
    val hex = listOf(32f to 12f, 49.32f to 22f, 49.32f to 42f, 32f to 52f, 14.68f to 42f, 14.68f to 22f)
    addPath(path("M32 12 L49.32 22 L49.32 42 L32 52 L14.68 42 L14.68 22Z"), stroke = white, strokeAlpha = .45f,
        strokeLineWidth = 1.8f, strokeLineJoin = StrokeJoin.Round)
    addPath(path(hex.joinToString("") { (x, y) -> "M32 32L$x $y" }), stroke = white, strokeLineWidth = 1.8f,
        strokeLineCap = StrokeCap.Round)
    for ((x, y) in hex) addPath(path(circle(x, y, 4f)), fill = white)
    addPath(path(circle(32f, 32f, 9f)), fill = blue)
    val house = SolidColor(Color(0xFF7FB8E0))
    addPath(path("M32 24.5 L24 31.5 L26.6 31.5 L26.6 39 L37.4 39 L37.4 31.5 L40 31.5Z"), fill = house, stroke = house,
        strokeLineWidth = 1.5f, strokeLineJoin = StrokeJoin.Round)
}.build()

@Composable
fun LogoImage(size: Int = 36) {
    Image(rememberVectorPainter(Logo), contentDescription = null,
        modifier = Modifier.size(size.dp).clip(RoundedCornerShape(8.dp)))
}

@Composable
fun LineIcon(icon: ImageVector, tint: Color, size: Int = 20) {
    androidx.compose.material3.Icon(rememberVectorPainter(icon) as Painter, contentDescription = null, tint = tint,
        modifier = Modifier.size(size.dp))
}

// ---- elementi della pagina ------------------------------------------------------------------------

/** Spia rotonda: verde, rossa, gialla (in corso) o grigia, con l'alone come nella pagina della sonda. */
@Composable
fun Led(color: Color, halo: Boolean = true) {
    Canvas(Modifier.size(20.dp)) {
        if (halo) drawCircle(color.copy(alpha = .25f), radius = 10.dp.toPx())
        drawCircle(color, radius = 7.dp.toPx())
    }
}

@Composable
fun ledColor(ok: Boolean?): Color = when (ok) { true -> pal.ok; false -> pal.bad; null -> pal.off }

/** Riquadro di una sezione: icona nel quadratino, titolo, spiegazione e contenuto. */
@Composable
fun Section(
    title: String, icon: ImageVector, hint: String? = null, danger: Boolean = false,
    trailing: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit = {},
) {
    val p = pal
    val tint = if (danger) p.bad else p.accent
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = p.panel,
        border = BorderStroke(1.dp, p.line)) {
        Column(Modifier.padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).background(tint.copy(alpha = .12f).compositeOverPanel(p.panel),
                    RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) { LineIcon(icon, tint) }
                Spacer(Modifier.width(14.dp))
                Text(title, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = p.ink)
                trailing?.invoke()
            }
            hint?.let { Text(it, Modifier.padding(start = 54.dp), fontSize = 14.sp, color = p.muted, lineHeight = 19.sp) }
            content()
        }
    }
}

private fun Color.compositeOverPanel(panel: Color): Color {
    val a = alpha
    return Color(red * a + panel.red * (1 - a), green * a + panel.green * (1 - a), blue * a + panel.blue * (1 - a))
}

/** Testo d'aiuto grigio sotto i campi. */
@Composable
fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, fontSize = 13.sp, color = pal.muted, lineHeight = 18.sp)
}

/** Esito di un'azione (Salvato, errore, prova del collegamento). */
@Composable
fun Msg(text: String, ok: Boolean) {
    Text(text, fontSize = 14.sp, color = if (ok) pal.ok else pal.bad, fontWeight = FontWeight.Medium)
}

/** Avviso colorato (come .note della pagina). */
@Composable
fun Note(text: String, color: Color) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        color = color.copy(alpha = .12f).compositeOverPanel(pal.panel), border = BorderStroke(1.dp, color.copy(alpha = .4f))) {
        Text(text, Modifier.padding(12.dp), fontSize = 14.sp, color = pal.ink)
    }
}
