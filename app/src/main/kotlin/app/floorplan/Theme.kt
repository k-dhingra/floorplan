package app.floorplan

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Colours for day and night. The map and the page around it share [paper], so the plan stands on the page itself. */
object Ink {
    var dark by mutableStateOf(false)
    private fun pick(day: Long, night: Long) = Color(if (dark) night else day)
    val main get() = pick(0xFF0B5563, 0xFFDCEBEB)
    val onMain get() = pick(0xFFFFFFFF, 0xFF0D2A31)
    val accent get() = pick(0xFF2F7F8E, 0xFF79B9C3)
    val line get() = pick(0xFF7C9095, 0xFF5F8289)
    val paper get() = pick(0xFFCDDADC, 0xFF0D2A31)
    val surface get() = pick(0xFFF7FAFA, 0xFF173C45)
    val text get() = pick(0xFF0D2A31, 0xFFE6F1F1)
    val muted get() = pick(0xFF3F565C, 0xFFA9C0C4)
    val rule get() = pick(0xFFB9C9CC, 0xFF2A505A)
    /** Rooms picked on the map, and anything else that is picked but isn't the main button. */
    val lit get() = pick(0xFF7CC4CF, 0xFF3F8E9C)
    val field get() = pick(0xFFDFE8E9, 0xFF285560)
    val problem get() = pick(0xFFA3221B, 0xFFFFB4A8)
    val floor get() = pick(0xFFE9F0F0, 0xFF22505A)
    /** Cleaned floor, out and back. */
    val swath get() = pick(0xFF79C1CC, 0xFFA4DBE0)
    val swathBack get() = pick(0xFF99D3DB, 0xFFC3EAEC)
}

@OptIn(ExperimentalTextApi::class)
private fun face(weight: FontWeight) =
    Font(R.font.hanken_grotesk, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))

private val hanken = FontFamily(face(FontWeight.Normal), face(FontWeight.Medium), face(FontWeight.SemiBold))

object Type {
    private fun style(size: Int, line: Int, weight: FontWeight, color: Color) = TextStyle(fontFamily = hanken, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp, color = color)
    val name get() = style(28, 32, FontWeight.SemiBold, Ink.text).copy(letterSpacing = (-.3).sp)
    val title get() = style(20, 26, FontWeight.SemiBold, Ink.text)
    val heading get() = style(17, 23, FontWeight.SemiBold, Ink.text)
    val body get() = style(16, 22, FontWeight.Normal, Ink.text)
    val small get() = style(14, 19, FontWeight.Normal, Ink.muted)
}

@Composable
fun FloorplanTheme(content: @Composable () -> Unit) {
    val square = RoundedCornerShape(0.dp)
    MaterialTheme(
        colorScheme = (if (Ink.dark) darkColorScheme() else lightColorScheme()).copy(
            primary = Ink.main, onPrimary = Ink.onMain, secondary = Ink.accent, background = Ink.paper,
            surface = Ink.surface, onSurface = Ink.text, onBackground = Ink.text, onSurfaceVariant = Ink.muted,
            outline = Ink.line, outlineVariant = Ink.rule, error = Ink.problem, surfaceContainerHigh = Ink.surface, surfaceContainer = Ink.surface,
            surfaceContainerHighest = Ink.field, primaryContainer = Ink.lit, onPrimaryContainer = Ink.text, secondaryContainer = Ink.lit, tertiaryContainer = Ink.lit,
        ),
        shapes = Shapes(square, square, square, square, square),
        typography = Typography(bodyLarge = Type.body, bodyMedium = Type.body, labelLarge = Type.heading, bodySmall = Type.small, headlineSmall = Type.title),
        content = content,
    )
}

/** Scrolling page whose content stays a readable width on tablets and unfolded phones. */
@Composable
fun Modifier.page(width: androidx.compose.ui.unit.Dp = 640.dp) =
    fillMaxSize().verticalScroll(rememberScrollState()).wrapContentWidth().widthIn(max = width).fillMaxWidth()

/** Map above the controls on a phone, beside them on a wide screen. */
@Composable
fun MapAndPanel(map: @Composable (Modifier) -> Unit, panel: @Composable () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    if (maxWidth >= 700.dp) Row {
        map(Modifier.weight(1f).fillMaxHeight())
        Box(Modifier.width(360.dp).fillMaxHeight(), Alignment.BottomStart) { Box(Modifier.verticalScroll(rememberScrollState())) { panel() } }
    } else Column {
        map(Modifier.weight(1f).fillMaxWidth())
        panel()
    }
}

@Composable
fun MainButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) = Button(
    onClick, modifier.heightIn(min = 56.dp), enabled = enabled && !busy, shape = RectangleShape,
    colors = ButtonDefaults.buttonColors(Ink.main, Ink.onMain, Ink.rule, Ink.muted), contentPadding = PaddingValues(horizontal = 16.dp),
) {
    if (busy) { CircularProgressIndicator(Modifier.size(18.dp), color = Ink.muted, strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)) }
    Text(text, style = Type.heading.copy(color = Color.Unspecified), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
fun QuietButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) = Button(
    onClick, modifier.heightIn(min = 50.dp), enabled = enabled, shape = RectangleShape,
    colors = ButtonDefaults.buttonColors(Ink.surface, Ink.text, Ink.surface, Ink.muted.copy(alpha = .6f)),
    contentPadding = PaddingValues(horizontal = 14.dp),
) { Text(text, style = Type.heading.copy(color = Color.Unspecified), maxLines = 1, overflow = TextOverflow.Ellipsis) }

/** A square button that is only a symbol. [label] is read out. */
@Composable
fun SymbolButton(icon: Int, label: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) = Box(
    modifier.size(56.dp).background(Ink.surface).clickable(enabled = enabled, role = Role.Button, onClick = onClick), Alignment.Center,
) { Icon(painterResource(icon), label, Modifier.size(24.dp), tint = if (enabled) Ink.text else Ink.line) }

@Composable
fun Tile(text: String, icon: Int, modifier: Modifier = Modifier, enabled: Boolean = true, on: Boolean = false, onClick: () -> Unit) = Column(
    modifier.heightIn(min = 92.dp).background(if (on) Ink.main else Ink.field).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(14.dp),
    Arrangement.SpaceBetween,
) {
    val ink = if (on) Ink.onMain else if (enabled) Ink.text else Ink.muted
    Icon(painterResource(icon), null, Modifier.size(24.dp), tint = ink)
    Text(text, Modifier.padding(top = 12.dp), style = Type.small.copy(color = ink, fontWeight = FontWeight.Medium))
}

/** Related settings on one flat sheet. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().background(Ink.surface).padding(horizontal = 16.dp, vertical = 8.dp), content = content)

@Composable
fun Choice(text: String, chosen: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, tight: Boolean = false, role: Role = Role.RadioButton, style: TextStyle = if (tight) Type.small else Type.body, onClick: () -> Unit) = Box(
    modifier.heightIn(min = 46.dp).background(if (chosen) Ink.main else Ink.surface)
        .selectable(chosen, enabled = enabled, role = role, onClick = onClick).padding(horizontal = if (tight) 3.dp else 14.dp),
    Alignment.Center,
) { Text(text, style = style.copy(color = if (chosen) Ink.onMain else if (enabled) Ink.text else Ink.muted, fontWeight = FontWeight.Medium), maxLines = 1) }

/**
 * Choices of exactly the same width, whatever they say. Where the longest word wouldn't fit in its share, as on a
 * narrow phone or with large text, all of them get the same smaller type instead of one word breaking in the middle.
 */
@Composable
fun <T> Even(values: List<T>, label: (T) -> String, gap: Dp, modifier: Modifier, one: @Composable RowScope.(Int, T, TextStyle) -> Unit) = BoxWithConstraints(modifier.fillMaxWidth()) {
    val style = Type.small.copy(fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    val measurer = rememberTextMeasurer(); val density = LocalDensity.current; val names = values.map(label)
    val fitted = remember(names, maxWidth, density, style) {
        val room = with(density) { ((maxWidth - gap * (names.size - 1)) / names.size.coerceAtLeast(1) - 6.dp).toPx() }
        val longest = names.flatMap { it.split(' ') }.maxOfOrNull { measurer.measure(it, style, softWrap = false).size.width } ?: 0
        if (longest <= room) style else (room / longest * .98f).coerceIn(.6f, 1f).let { style.copy(fontSize = style.fontSize * it) }
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(gap), Alignment.Bottom) { values.forEachIndexed { i, v -> one(i, v, fitted) } }
}

/** One choice of a few short ones, side by side. */
@Composable
fun <T> Segments(values: List<T>, chosen: T?, label: (T) -> String, modifier: Modifier = Modifier, enabled: Boolean = true, onPick: (T) -> Unit) = Even(values, label, 3.dp, modifier) { _, v, style ->
        val on = v == chosen
        Box(
            Modifier.weight(1f).height(if (LocalDensity.current.fontScale > 1.15f) 60.dp else 46.dp).background(if (on) Ink.main else Ink.field)
                .selectable(on, enabled = enabled, role = Role.RadioButton) { onPick(v) }.padding(horizontal = 3.dp),
            Alignment.Center,
        ) { Text(label(v), style = style.copy(color = if (on) Ink.onMain else if (enabled) Ink.text else Ink.muted), maxLines = 2) }
}

/** Choices standing side by side. When [rising], each is taller than the last, so stronger looks stronger. */
@Composable
fun <T> Bars(values: List<T>, chosen: T?, label: (T) -> String, rising: Boolean, modifier: Modifier = Modifier, enabled: (T) -> Boolean = { true }, onPick: (T) -> Unit) = Even(values, label, 6.dp, modifier) { i, v, style ->
        val on = v == chosen
        val part = if (rising && values.size > 1) .46f + .54f * i / (values.size - 1) else .7f
        Box(
            Modifier.weight(1f).fillMaxHeight(part).background(if (on) Ink.main else Ink.surface)
                .selectable(on, enabled = enabled(v), role = Role.RadioButton) { onPick(v) }.padding(horizontal = 3.dp, vertical = if (rising) 14.dp else 8.dp),
            Alignment.BottomCenter,
        ) { Text(label(v), style = style.copy(color = if (on) Ink.onMain else if (enabled(v)) Ink.text else Ink.line), maxLines = if (rising) 2 else 3) }
}

/** How much life is left. Red only when it needs attention. */
@Composable
fun Meter(percent: Int, modifier: Modifier = Modifier, low: Int = 10) = Box(modifier.height(8.dp).background(Ink.field)) {
    Box(Modifier.fillMaxWidth(percent.coerceIn(0, 100) / 100f).fillMaxHeight().background(if (percent <= low) Ink.problem else Ink.main))
}

/** Square, like everything else that can be pressed. Give it [onChange] only when its row isn't already the switch. */
@Composable
fun Toggle(on: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, onChange: ((Boolean) -> Unit)? = null) {
    val at by animateFloatAsState(if (on) 1f else 0f, tween(160), label = "switch")
    val press = if (onChange == null) modifier else modifier.toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(vertical = 10.dp)
    Box(press.size(50.dp, 28.dp).background(if (on && enabled) Ink.main else if (on) Ink.line else Ink.rule).padding(4.dp)) {
        Box(Modifier.offset { IntOffset((22.dp.toPx() * at).roundToInt(), 0) }.size(20.dp).background(if (on) Ink.onMain else Ink.surface))
    }
}

@Composable
fun SwitchRow(title: String, on: Boolean?, detail: String? = null, enabled: Boolean = true, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) = Row(
    modifier.fillMaxWidth().heightIn(min = 54.dp)
        .toggleable(on == true, enabled = enabled && on != null, role = Role.Switch, onValueChange = onChange)
        .padding(vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(end = 12.dp)) {
        Text(title, style = Type.body)
        val note = if (on == null) "Not reported yet" else detail
        if (note != null) Text(note, style = Type.small)
    }
    Toggle(on == true, enabled = on != null)
}

@Composable
fun LinkRow(title: String, value: String? = null, enabled: Boolean = true, detail: String? = null, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = enabled, onClick = onClick).padding(vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, style = Type.body)
        if (detail != null) Text(detail, style = Type.small)
    }
    if (value != null) Text(value, style = Type.small)
    Icon(painterResource(R.drawable.ic_next), null, Modifier.padding(start = 6.dp).size(20.dp), tint = Ink.muted)
}

/** Does something straight away, so it has no arrow and no box. */
@Composable
fun ActionRow(title: String, enabled: Boolean = true, onClick: () -> Unit) = Box(
    Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick), Alignment.CenterStart,
) { Text(title, style = Type.heading.copy(color = if (enabled) Ink.main else Ink.muted)) }

@Composable
fun Bar(title: String, onBack: () -> Unit, action: @Composable RowScope.() -> Unit = {}) = Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically,
) {
    IconButton(onBack, Modifier.size(48.dp)) { Icon(painterResource(R.drawable.ic_back), "Back", tint = Ink.text) }
    Text(title, Modifier.weight(1f).padding(start = 4.dp), style = Type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    action()
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().padding(top = 28.dp)) {
    Text(title, Modifier.padding(bottom = 10.dp), style = Type.title)
    Panel(content = content)
}

@Composable
fun Problem(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.fillMaxWidth(), style = Type.small.copy(color = Ink.problem))
