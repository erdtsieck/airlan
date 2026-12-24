package io.github.erdtsieck.airlan.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePickerDialog
import androidx.compose.material3.TimePickerDialogDefaults
import androidx.compose.material3.TimePickerDisplayMode
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.erdtsieck.airlan.R
import io.github.erdtsieck.airlan.data.StoredUnit
import io.github.erdtsieck.airlan.data.aimsBothVanes
import io.github.erdtsieck.airlan.data.macLabel
import io.github.erdtsieck.airlan.ui.MainViewModel.Companion.TEMP_MAX
import io.github.erdtsieck.airlan.ui.MainViewModel.Companion.TEMP_MIN
import io.github.erdtsieck.airlan.wfrac.AirconState
import io.github.erdtsieck.airlan.wfrac.Mode
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/** One row of chips: the lengths people pick most. Longer runs are what the schedule is for. */
private val TIMER_MINUTES = listOf(30, 60, 120, 240)

private val GAP = 8.dp

/**
 * The least width and height to tap. Compose extends anything smaller to it by itself, as far
 * as its neighbours leave room: controls drawn smaller are spaced so that they do.
 */
internal val TOUCH = 48.dp
private val CHIP_PADDING = 8.dp

/**
 * Equal buttons side by side, [maxColumns] to a row, or fewer when the longest label would
 * not fit (a large font, a narrow column, a long translation): then they wrap onto more rows,
 * all equally long so that none is left over.
 * Labels are measured, so a button never cuts its text off. [chrome] is the width a button
 * adds around its label (padding, icon, border).
 */
@Composable
private fun FittingGrid(
    labels: List<String>,
    maxColumns: Int,
    chrome: Dp,
    modifier: Modifier = Modifier,
    item: @Composable (index: Int, modifier: Modifier) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val style = LocalTextStyle.current.copy(fontWeight = FontWeight.Medium)
    val density = LocalDensity.current
    // A little slack for rounding.
    val needed = with(density) { labels.maxOf { measurer.measure(it, style, maxLines = 1).size.width }.toDp() } + chrome + 2.dp
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = (maxColumns downTo 1).first { n -> n == 1 || (labels.size % n == 0 && (maxWidth - GAP * (n - 1)) / n >= needed) }
        Column(verticalArrangement = Arrangement.spacedBy(GAP)) {
            labels.indices.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    row.forEach { i -> item(i, Modifier.weight(1f)) }
                }
            }
        }
    }
}

private fun fmt(t: Double?) = t?.let { String.format(Locale.getDefault(), "%.1f", it) } ?: "–"

@Composable
private fun displayName(state: UiState, unit: UnitUi) =
    unit.stored.name ?: stringResource(R.string.new_unit, state.unnamedIndex(unit))

@Composable
internal fun modeName(mode: Mode?) = stringResource(
    when (mode) {
        Mode.COOL -> R.string.cool
        Mode.HEAT -> R.string.heat
        Mode.AUTO -> R.string.mode_auto
        Mode.FAN -> R.string.mode_fan
        Mode.DRY -> R.string.mode_dry
        null -> R.string.mode_unknown
    },
)

// ---------- building blocks ----------

private val PAGE_PADDING = 16.dp
private val COLUMN_GAP = 16.dp

/** The widest a column of cards gets, and the least it needs to stand beside another at the normal font size. */
private val COLUMN_MAX = 448.dp
private val COLUMN_MIN = 280.dp

/**
 * A screen: its content, which scrolls, and below it the status of the last action, which
 * does not. The content is told whether the window is wide enough for two columns (a tablet,
 * an unfolded phone, a phone on its side); see [Columns].
 */
@Composable
internal fun Page(state: UiState, onDismissStatus: () -> Unit, content: @Composable ColumnScope.(wide: Boolean) -> Unit) {
    val c = LocalAirColors.current
    BoxWithConstraints(Modifier.fillMaxSize().background(c.bg).safeDrawingPadding()) {
        val columnMin = COLUMN_MIN * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val wide = maxWidth >= columnMin * 2 + COLUMN_GAP + PAGE_PADDING * 2
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(
                Modifier
                    .weight(1f)
                    .widthIn(max = (if (wide) COLUMN_MAX * 2 + COLUMN_GAP else COLUMN_MAX) + PAGE_PADDING * 2)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(PAGE_PADDING),
            ) { content(wide) }
            StatusBar(state, onDismissStatus, Modifier.widthIn(max = COLUMN_MAX + PAGE_PADDING * 2))
        }
    }
}

/** What comes [first] and what comes after it: side by side when [wide], else one below the other. */
@Composable
internal fun ColumnScope.Columns(wide: Boolean, first: @Composable ColumnScope.() -> Unit, then: @Composable ColumnScope.() -> Unit) {
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(COLUMN_GAP)) {
            Column(Modifier.weight(1f), content = first)
            Column(Modifier.weight(1f), content = then)
        }
    } else {
        first()
        then()
    }
}

@Composable
internal fun Card(modifier: Modifier = Modifier, accent: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val c = LocalAirColors.current
    Column(
        modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(c.card)
            .border(BorderStroke(1.dp, accent ?: c.line), RoundedCornerShape(20.dp))
            .padding(horizontal = 18.dp, vertical = 16.dp),
        content = content,
    )
}

@Composable
internal fun Pill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    filled: Color? = null,
    textColor: Color? = null,
    icon: ImageVector? = null,
    shape: RoundedCornerShape = RoundedCornerShape(12.dp),
    horizontalPadding: Dp = 14.dp,
    verticalPadding: Dp = 11.dp,
) {
    val c = LocalAirColors.current
    Row(
        modifier
            .clip(shape)
            .background(filled ?: c.card)
            .border(1.dp, filled ?: c.line, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val color = (textColor ?: if (filled != null) c.onFill else c.text).copy(alpha = if (enabled) 1f else 0.4f)
        if (icon != null) {
            Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        // Never cut a label off: one too long for the button wraps (see FittingGrid for keeping it on one line).
        Text(text, color = color, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun RoundButton(
    icon: ImageVector? = null,
    label: String,
    onClick: () -> Unit,
    size: Dp,
    enabled: Boolean,
    filled: Color? = null,
    text: String? = null,
) {
    val c = LocalAirColors.current
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(filled ?: Color.Transparent)
            .border(1.dp, if (filled != null) filled else c.line, CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        val tint = (if (filled != null && filled != c.line) c.onFill else c.text).copy(alpha = if (enabled) 1f else 0.4f)
        if (icon != null) Icon(icon, null, tint = tint, modifier = Modifier.size(size * 0.45f))
        if (text != null) Text(text, color = tint, fontSize = 30.sp, modifier = Modifier.clearAndSetSemantics {})
    }
}

/**
 * How the last action goes: waiting, its result, or why it failed. It has its own place under
 * the scrolling content rather than over it, so it hides nothing, and stays until the next
 * action or until it is dismissed, which is possible once the action is over. Screen readers
 * speak it when it appears or changes.
 */
@Composable
private fun StatusBar(state: UiState, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val c = LocalAirColors.current
    val status = state.status ?: return
    val text = when {
        status.plural -> pluralStringResource(status.text, status.arg ?: 0, status.arg ?: 0)
        status.arg != null -> stringResource(status.text, status.arg)
        else -> stringResource(status.text)
    }
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .heightIn(min = TOUCH)
            .clip(shape)
            .background(c.card)
            .border(1.dp, if (status.isError) c.danger else c.line, shape)
            .padding(start = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            state.statusUnit?.let { displayName(state, it) + ": " + text } ?: text,
            color = if (status.isError) c.danger else c.text,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f).padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (status.inProgress) {
            Spacer(Modifier.width(18.dp))
        } else {
            Box(
                Modifier.size(TOUCH).clip(CircleShape).clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AirIcons.close, stringResource(R.string.dismiss), tint = c.muted, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Marks a simulated unit next to its name, so it is never mistaken for a real one. */
@Composable
private fun DemoBadge(modifier: Modifier = Modifier) {
    val c = LocalAirColors.current
    Text(
        stringResource(R.string.demo_badge),
        color = c.muted,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = modifier
            .border(1.dp, c.line, RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) = Text(text, color = LocalAirColors.current.muted, fontSize = 14.sp, modifier = modifier)

@Composable
internal fun Heading(text: String) =
    Text(
        text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = LocalAirColors.current.text,
        modifier = Modifier.padding(bottom = 8.dp).semantics { heading() },
    )

// ---------- unit screen ----------

@Composable
fun UnitScreen(
    state: UiState,
    permission: NetworkPermission,
    onSelect: (String) -> Unit,
    onManage: () -> Unit,
    onPower: (Boolean) -> Unit,
    onMode: (Mode) -> Unit,
    onFanSpeed: (Int) -> Unit,
    onVane: (Int) -> Unit,
    onVaneLR: (Int) -> Unit,
    onAuto3d: () -> Unit,
    onSilent: (Boolean) -> Unit,
    onNudge: (Double) -> Unit,
    onOffTimer: (minutes: Int) -> Unit,
    onCancelOffTimer: () -> Unit,
    onSchedule: () -> Unit,
    onRename: (String, String) -> Unit,
    onDismissStatus: () -> Unit,
) = Page(state, onDismissStatus) { wide ->
    val c = LocalAirColors.current
    val unit = state.selected ?: return@Page
    val s = unit.state
    val disabled = s == null || state.busy
    var renaming by remember { mutableStateOf(false) }

    // Every unit at a glance, each tile saying whether it runs: a compact grid rather than a
    // row of tabs, which hides units once there are more than fit. The gear closes the grid;
    // with a single unit it sits on the unit card instead.
    val single = state.units.size <= 1
    if (!single) UnitTiles(state, unit.stored.airconId, onSelect, onManage)

    if (!state.onLocalNetwork) Card(accent = c.heat.fill) { Hint(stringResource(R.string.home_network_only)) }
    if (unit.needsPermission) NetworkPermissionCard(permission)

    Columns(
        wide,
        first = {
            if (unit.stored.name == null) {
                var name by remember(unit.stored.airconId) { mutableStateOf("") }
                Card(accent = c.cool.fill) {
                    Heading(stringResource(R.string.name_this_unit))
                    Hint(stringResource(R.string.name_hint))
                    // The address and MAC tell new units apart, also from what other apps show.
                    Text(
                        unit.stored.host + " · " + stringResource(R.string.unit_mac, unit.stored.macLabel),
                        color = c.text,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(40) },
                            placeholder = { Text(stringResource(R.string.name_placeholder)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) onRename(unit.stored.airconId, name) }),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Pill(stringResource(R.string.save), { onRename(unit.stored.airconId, name) }, enabled = name.isNotBlank(), filled = c.text, textColor = c.bg)
                    }
                }
            }

            val color = if (s?.power == true) c.of(s.mode) else ModeColor(c.off)
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // The name comes first and in full: what does not fit beside it (the Demo badge,
                            // the pencil) moves to the next line instead of squeezing the name to "W…".
                            FlowRow(
                                Modifier.weight(1f),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(displayName(state, unit), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (unit.stored.demo) DemoBadge(Modifier.padding(start = 8.dp))
                                    // Drawn small, but wide enough to hit: nothing else to tap comes within [TOUCH] of its middle.
                                    Box(Modifier.width(TOUCH), contentAlignment = Alignment.Center) {
                                        Icon(
                                            AirIcons.edit,
                                            stringResource(R.string.rename),
                                            tint = c.muted,
                                            modifier = Modifier.size(28.dp).clip(CircleShape).clickable(role = Role.Button) { renaming = true }.padding(6.dp),
                                        )
                                    }
                                }
                            }
                            if (single) {
                                Spacer(Modifier.width(8.dp))
                                RoundButton(AirIcons.gear, stringResource(R.string.manage), onManage, 36.dp, enabled = true)
                                Spacer(Modifier.width(8.dp))
                            }
                        }
                        val climate = if (s == null) stringResource(unit.availability)
                        else listOfNotNull(
                            when {
                                s.indoorTemp != null && s.outdoorTemp != null -> stringResource(R.string.climate, fmt(s.indoorTemp), fmt(s.outdoorTemp))
                                s.indoorTemp != null -> stringResource(R.string.climate_indoor, fmt(s.indoorTemp))
                                else -> null
                            },
                            s.errorCode?.let { stringResource(R.string.fault, it) },
                        ).joinToString(" · ")
                        // Out of reach: why, unless "not on this network" says it already.
                        val problem = unit.error.takeUnless { unit.away }
                        Text(problem?.let { stringResource(it) } ?: climate, color = if (problem != null) c.danger else c.muted, fontSize = 14.sp)
                    }
                    RoundButton(
                        AirIcons.power,
                        stringResource(if (s?.power == true) R.string.turn_off else R.string.turn_on),
                        { onPower(s?.power != true) },
                        52.dp,
                        enabled = !disabled,
                        filled = if (s?.power == true) color.fill else c.line,
                    )
                }

                // Fan only has no temperature to set: one quiet line instead of the setpoint.
                if (s?.mode == Mode.FAN) {
                    Text(
                        stringResource(R.string.fan_no_temp),
                        color = c.muted,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp),
                    )
                } else {
                    val temp = state.pendingTemp ?: s?.presetTemp
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        RoundButton(null, stringResource(R.string.colder), { onNudge(-0.5) }, 56.dp, enabled = !disabled && (temp ?: 0.0) > TEMP_MIN, text = "−")
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                if (s == null) "–" else fmt(temp) + "°",
                                fontSize = 52.sp,
                                fontWeight = FontWeight.Light,
                                color = color.fill,
                                lineHeight = 56.sp,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            // Which mode the unit runs in, in its colour; "off" when it is off.
                            Text(
                                when {
                                    s == null -> "" // Not known, so not "off".
                                    s.power -> modeName(s.mode).lowercase(LocalConfiguration.current.locales[0])
                                    else -> stringResource(R.string.off)
                                },
                                color = if (s?.power == true) color.ink else c.muted,
                                fontSize = 13.sp,
                                fontWeight = if (s?.power == true) FontWeight.Medium else FontWeight.Normal,
                            )
                        }
                        RoundButton(null, stringResource(R.string.warmer), { onNudge(0.5) }, 56.dp, enabled = !disabled && (temp ?: 99.0) < TEMP_MAX, text = "+")
                    }
                }

                ModeSelector(s?.mode, on = s?.power == true, enabled = !disabled, onMode, Modifier.padding(top = 14.dp))
            }
        },
        then = {
            TimersCard(
                unit = unit.stored,
                power = s?.power == true,
                enabled = !disabled,
                onOffTimer = onOffTimer,
                onCancelOffTimer = onCancelOffTimer,
                onSchedule = onSchedule,
            )

            AirflowCard(
                s, unit.stored.aimsBothVanes, enabled = !disabled, onFanSpeed, onVane, onVaneLR, onAuto3d,
                hasSilent = unit.stored.hasSilent, silent = unit.stored.silent, onSilent = onSilent,
            )
        },
    )

    if (renaming) {
        RenameDialog(unit.stored.name ?: "", onDismiss = { renaming = false }) {
            renaming = false
            onRename(unit.stored.airconId, it)
        }
    }
}

/**
 * The switch-off timer and the schedule in one card. The timer counts down from now (chips),
 * so it is offered while the unit runs. The schedule shows its next switch and the week at a
 * glance here; it is edited on a screen of its own.
 */
@Composable
private fun TimersCard(
    unit: StoredUnit,
    power: Boolean,
    enabled: Boolean,
    onOffTimer: (Int) -> Unit,
    onCancelOffTimer: () -> Unit,
    onSchedule: () -> Unit,
) = Card {
    val c = LocalAirColors.current
    Heading(stringResource(R.string.auto_off))
    val off = unit.offTimer
    when {
        off != null -> PendingTimer(stringResource(R.string.off_at, clockTime(off.at)), off.at, onCancelOffTimer)
        power -> {
            val labels = TIMER_MINUTES.map { m -> if (m < 60) stringResource(R.string.minutes_short, m) else stringResource(R.string.hours_short, m / 60) }
            FittingGrid(labels, maxColumns = 4, chrome = CHIP_PADDING * 2 + 2.dp) { i, modifier ->
                Pill(labels[i], { onOffTimer(TIMER_MINUTES[i]) }, modifier, enabled = enabled, horizontalPadding = CHIP_PADDING, verticalPadding = 9.dp)
            }
        }
        else -> Hint(stringResource(R.string.turn_on_for_timer))
    }

    Box(Modifier.padding(vertical = 14.dp).fillMaxWidth().height(1.dp).background(c.line))

    ScheduleSummary(unit.schedule, onSchedule)
}

internal fun clockTime(at: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))

/** A timer that is set: when it goes off, how long from now, and a way to cancel it. */
@Composable
private fun PendingTimer(text: String, at: Long, onCancel: () -> Unit) {
    val c = LocalAirColors.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(at) {
        while (true) {
            now = System.currentTimeMillis()
            delay(15_000)
        }
    }
    val minutes = ((at - now + 59_999) / 60_000).coerceAtLeast(0).toInt()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(text, fontWeight = FontWeight.Bold, fontSize = 18.sp, color = c.text)
            Hint(
                when {
                    minutes >= 60 && minutes % 60 == 0 -> stringResource(R.string.remaining_whole_hours, minutes / 60)
                    minutes >= 60 -> stringResource(R.string.remaining_hours, minutes / 60, minutes % 60)
                    else -> stringResource(R.string.remaining_minutes, minutes)
                },
            )
        }
        Spacer(Modifier.width(12.dp))
        Pill(stringResource(R.string.cancel), onCancel)
    }
}

/**
 * A clock to pick a time of day on, or the keyboard entry it can switch to. Only the picker
 * goes in the content: the dialog sizes itself to it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimeDialog(initialHour: Int, initialMinute: Int, onDismiss: () -> Unit, onSet: (hour: Int, minute: Int) -> Unit) {
    val state = rememberTimePickerState(initialHour = initialHour, initialMinute = initialMinute)
    var mode by remember { mutableStateOf(TimePickerDisplayMode.Picker) }
    TimePickerDialog(
        onDismissRequest = onDismiss,
        title = { TimePickerDialogDefaults.Title(displayMode = mode) },
        modeToggleButton = {
            TimePickerDialogDefaults.DisplayModeToggle(
                onDisplayModeChange = {
                    mode = if (mode == TimePickerDisplayMode.Picker) TimePickerDisplayMode.Input else TimePickerDisplayMode.Picker
                },
                displayMode = mode,
            )
        },
        confirmButton = { TextButton({ onSet(state.hour, state.minute) }) { Text(stringResource(R.string.set_timer)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    ) {
        if (mode == TimePickerDisplayMode.Picker) TimePicker(state) else TimeInput(state)
    }
}

internal val MODES = listOf(
    Mode.AUTO to AirIcons.auto,
    Mode.COOL to AirIcons.cool,
    Mode.HEAT to AirIcons.heat,
    Mode.DRY to AirIcons.dry,
    Mode.FAN to AirIcons.fan,
)

/**
 * The five operating modes as one segmented row of icons, in the order of the remote. The
 * [selected] mode is filled in its colour (outlined while the unit is not [on]); its name is
 * under the setpoint, so no label has to fit a fifth of the width. Each icon is named for
 * screen readers.
 */
@Composable
internal fun ModeSelector(selectedMode: Mode?, on: Boolean, enabled: Boolean, onMode: (Mode) -> Unit, modifier: Modifier = Modifier) {
    val c = LocalAirColors.current
    val track = RoundedCornerShape(16.dp)
    val groupLabel = stringResource(R.string.mode)
    Row(
        modifier
            .fillMaxWidth()
            .semantics { contentDescription = groupLabel }
            .clip(track)
            .background(c.bg)
            .border(1.dp, c.line, track)
            .padding(4.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((mode, icon) in MODES) {
            val selected = selectedMode == mode
            val color = c.of(mode).fill
            val shape = RoundedCornerShape(12.dp)
            val name = modeName(mode)
            Box(
                Modifier
                    .weight(1f)
                    .height(44.dp)
                    .clip(shape)
                    .background(if (selected && on) color else if (selected) c.card else Color.Transparent)
                    .border(if (selected && !on) 1.5.dp else 0.dp, if (selected && !on) color else Color.Transparent, shape)
                    .selectable(selected, enabled = enabled, role = Role.RadioButton) { if (!selected) onMode(mode) }
                    .semantics { contentDescription = name },
                contentAlignment = Alignment.Center,
            ) {
                val tint = when {
                    selected && on -> c.onFill
                    selected -> color
                    else -> c.muted
                }
                Icon(icon, null, tint = tint.copy(alpha = if (enabled) 1f else 0.4f), modifier = Modifier.size(22.dp))
            }
        }
    }
}

@Composable
private fun UnitTiles(state: UiState, selectedId: String, onSelect: (String) -> Unit, onManage: () -> Unit) {
    // A name may wrap, but never inside a word: one column when a word does not fit a tile.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = tileNameStyle()
    val longestWord = state.units.flatMap { displayName(state, it).split(' ') }
        .maxOf { with(density) { measurer.measure(it, style, maxLines = 1).size.width.toDp() } }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        val wanted = if (maxWidth >= 600.dp) 3 else 2
        val columns = (wanted downTo 1).first { n -> n == 1 || (maxWidth - GAP * (n - 1)) / n - TILE_CHROME >= longestWord }
        val rows = state.units.chunked(columns)
        Column(verticalArrangement = Arrangement.spacedBy(GAP)) {
            rows.forEachIndexed { r, row ->
                val last = r == rows.lastIndex
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(GAP),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    row.forEach { u ->
                        UnitTile(state, u, u.stored.airconId == selectedId, Modifier.weight(1f).fillMaxHeight()) { onSelect(u.stored.airconId) }
                    }
                    // The gear ends the last row: in an empty cell when there is one, else
                    // beside the tiles, which then give up its width.
                    if (last) {
                        if (row.size < columns) {
                            repeat(columns - row.size - 1) { Spacer(Modifier.weight(1f)) }
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { GearButton(onManage) }
                        } else {
                            GearButton(onManage)
                        }
                    }
                }
            }
        }
    }
}

private val TILE_HEIGHT = 44.dp

@Composable
private fun GearButton(onManage: () -> Unit) = RoundButton(AirIcons.gear, stringResource(R.string.manage), onManage, TILE_HEIGHT, enabled = true)

/**
 * A unit's name with a dot for how it stands (filled in the mode's colour: on; grey: off;
 * hollow red: out of reach) and, when on, its set temperature. Nothing is cut off: the name
 * wraps, and the temperature goes below it when the two do not fit on one line.
 */
@Composable
private fun UnitTile(state: UiState, u: UnitUi, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalAirColors.current
    val s = u.state
    val on = s?.power == true
    val color = if (on) c.of(s.mode) else ModeColor(c.off)
    val unreachable = s == null && (u.error != null || u.needsPermission)
    val standing = when {
        on -> stringResource(R.string.tile_on, modeName(s.mode))
        s != null -> stringResource(R.string.tile_off)
        unreachable -> stringResource(u.availability)
        else -> ""
    }
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .heightIn(min = TILE_HEIGHT)
            .clip(shape)
            .background(if (selected) c.selectedTile else c.card)
            .border(if (selected) 2.dp else 1.dp, if (selected) c.text else c.line, shape)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val name = displayName(state, u)
        val nameStyle = tileNameStyle()
        val tempStyle = nameStyle.copy(fontSize = 14.sp)
        val temp = if (on) fmt(s.presetTemp) + "°" else null
        Row(verticalAlignment = Alignment.Top) {
            // As tall as the name's first line, so the dot sits beside it.
            Box(Modifier.height(with(LocalDensity.current) { TILE_LINE.toDp() }), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (s != null) color.fill else Color.Transparent)
                        .border(1.5.dp, if (unreachable) c.danger else if (s != null) color.fill else c.off, CircleShape)
                        .semantics { contentDescription = standing },
                )
            }
            Spacer(Modifier.width(8.dp))
            NameAndTemperature(name, nameStyle, temp, tempStyle, color.ink, Modifier.weight(1f))
        }
    }
}

private val TILE_LINE = 20.sp

/** What a tile adds around the name: padding, the dot and its gap, the border. */
private val TILE_CHROME = 12.dp * 2 + 10.dp + 8.dp + 2.dp * 2

@Composable
private fun tileNameStyle() = LocalTextStyle.current.copy(fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = TILE_LINE)

/**
 * The name with the temperature at the end of its first line, or, when the two do not fit
 * side by side, the temperature on a line of its own below the name. A layout of its own
 * rather than BoxWithConstraints: the tile rows ask for intrinsic sizes, which that cannot give.
 */
@Composable
private fun NameAndTemperature(name: String, nameStyle: TextStyle, temp: String?, tempStyle: TextStyle, tempColor: Color, modifier: Modifier) {
    val c = LocalAirColors.current
    Layout(
        content = {
            Text(name, color = c.text, style = nameStyle)
            if (temp != null) Text(temp, color = tempColor, style = tempStyle, maxLines = 1)
        },
        modifier = modifier,
        measurePolicy = NameAndTemperaturePolicy,
    )
}

/** Measures [NameAndTemperature]; with intrinsics of its own, as the tile rows ask for them. */
private object NameAndTemperaturePolicy : MeasurePolicy {
    private const val GAP_DP = 6

    /** Whether the temperature fits beside the name in [width], and the width the name gets. */
    private fun IntrinsicMeasureScope.split(measurables: List<IntrinsicMeasurable>, width: Int): Pair<Boolean, Int> {
        val temp = measurables.getOrNull(1)?.let { it.maxIntrinsicWidth(Constraints.Infinity) + GAP_DP.dp.roundToPx() } ?: 0
        val beside = measurables[0].maxIntrinsicWidth(Constraints.Infinity) + temp <= width
        return beside to if (beside) width - temp else width
    }

    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val tempPlaceable = measurables.getOrNull(1)?.measure(Constraints())
        val natural = measurables[0].maxIntrinsicWidth(Constraints.Infinity) + (tempPlaceable?.let { it.width + GAP_DP.dp.roundToPx() } ?: 0)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else natural
        val (beside, nameWidth) = split(measurables, width)
        val namePlaceable = measurables[0].measure(Constraints(maxWidth = nameWidth))
        val tempHeight = tempPlaceable?.height ?: 0
        val height = if (beside) maxOf(namePlaceable.height, tempHeight) else namePlaceable.height + tempHeight
        return layout(width, height) {
            namePlaceable.place(0, 0)
            tempPlaceable?.place(width - tempPlaceable.width, if (beside) 0 else namePlaceable.height)
        }
    }

    private fun IntrinsicMeasureScope.height(measurables: List<IntrinsicMeasurable>, width: Int): Int {
        val (beside, nameWidth) = split(measurables, width)
        val name = measurables[0].minIntrinsicHeight(nameWidth)
        val temp = measurables.getOrNull(1)?.minIntrinsicHeight(Constraints.Infinity) ?: 0
        return if (beside) maxOf(name, temp) else name + temp
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) = height(measurables, width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) = height(measurables, width)

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) =
        maxOf(measurables[0].minIntrinsicWidth(height), measurables.getOrNull(1)?.maxIntrinsicWidth(height) ?: 0)

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) =
        measurables[0].maxIntrinsicWidth(height) + (measurables.getOrNull(1)?.let { it.maxIntrinsicWidth(height) + GAP_DP.dp.roundToPx() } ?: 0)
}

// ---------- manage screen ----------

private val ARROW = 40.dp

@Composable
fun ManageScreen(
    state: UiState,
    permission: NetworkPermission,
    onDone: () -> Unit,
    onScan: () -> Unit,
    onAdd: (String, () -> Unit) -> Unit,
    onDemo: () -> Unit,
    onRename: (String, String) -> Unit,
    onMove: (String, Int) -> Unit,
    onForget: (String) -> Unit,
    onShareDiagnostics: (String) -> Unit,
    onDismissStatus: () -> Unit,
) = Page(state, onDismissStatus) { wide ->
    val c = LocalAirColors.current
    var renaming by remember { mutableStateOf<UnitUi?>(null) }
    var forgetting by remember { mutableStateOf<UnitUi?>(null) }

    // Back returns to the unit screen, like Done. Without units this is the home screen, and
    // back leaves the app. The dialogs below are windows of their own and handle back first.
    BackHandler(enabled = state.units.isNotEmpty(), onBack = onDone)

    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.manage), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = c.text, modifier = Modifier.weight(1f).semantics { heading() })
        if (state.units.isNotEmpty()) Pill(stringResource(R.string.done), onDone)
    }

    if (!state.onLocalNetwork) Card(accent = c.heat.fill) { Hint(stringResource(R.string.home_network_only)) }
    // Without the local network permission there is nothing to search or add by address;
    // the units already known stay listed, and the demo unit works as ever.
    if (!state.networkAllowed) NetworkPermissionCard(permission)

    Columns(
        wide,
        first = {
            if (state.networkAllowed || state.units.isNotEmpty()) Card {
                if (state.units.isEmpty()) Hint(stringResource(R.string.no_units))
                state.units.forEachIndexed { i, u ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(c.line))
                    val name = displayName(state, u)
                    // A demo unit has no address; say what it is instead.
                    val detail = (if (u.stored.demo) stringResource(R.string.demo_badge) else u.stored.host) + " · " + stringResource(u.availability)
                    val mac = if (u.stored.demo) null else stringResource(R.string.unit_mac, u.stored.macLabel)
                    val actions = listOf(stringResource(R.string.rename), stringResource(R.string.forget))
                    Column(Modifier.padding(vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(name, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Hint(detail)
                            }
                            // The tiles on the unit screen follow this order.
                            if (state.units.size > 1) {
                                Row(Modifier.padding(start = 8.dp), horizontalArrangement = Arrangement.spacedBy(TOUCH - ARROW)) {
                                    RoundButton(AirIcons.up, stringResource(R.string.move_up, name), { onMove(u.stored.airconId, -1) }, ARROW, enabled = i > 0)
                                    RoundButton(AirIcons.down, stringResource(R.string.move_down, name), { onMove(u.stored.airconId, 1) }, ARROW, enabled = i < state.units.lastIndex)
                                }
                            }
                        }
                        // Full width, below the arrows: a MAC address does not break nicely.
                        if (mac != null) Hint(mac)
                        FittingGrid(actions, maxColumns = 2, chrome = CHIP_PADDING * 2 + 2.dp, Modifier.padding(top = 10.dp)) { b, modifier ->
                            if (b == 0) Pill(actions[0], { renaming = u }, modifier, horizontalPadding = CHIP_PADDING)
                            else Pill(actions[1], { forgetting = u }, modifier, textColor = c.danger, horizontalPadding = CHIP_PADDING)
                        }
                        // Needed rarely, so a quiet link rather than a third button.
                        Text(
                            stringResource(R.string.share_diagnostics),
                            color = c.muted,
                            fontSize = 14.sp,
                            textDecoration = TextDecoration.Underline,
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(role = Role.Button) { onShareDiagnostics(u.stored.airconId) }
                                .heightIn(min = 40.dp)
                                .padding(horizontal = 4.dp, vertical = 10.dp),
                        )
                    }
                }
                if (state.networkAllowed) {
                    Pill(
                        stringResource(R.string.search_network),
                        onScan,
                        Modifier.padding(top = 12.dp),
                        enabled = !state.scanning,
                        filled = c.text,
                        textColor = c.bg,
                    )
                }
            }
        },
        then = {
            if (state.units.none { it.stored.demo }) {
                Card {
                    Heading(stringResource(R.string.demo_title))
                    Hint(stringResource(R.string.demo_hint))
                    Pill(stringResource(R.string.try_demo), onDemo, Modifier.padding(top = 12.dp))
                }
            }

            if (state.networkAllowed) Card {
                var host by remember { mutableStateOf("") }
                Heading(stringResource(R.string.add_by_address))
                Hint(stringResource(R.string.add_by_address_hint))
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it.filter { ch -> ch.isDigit() || ch == '.' }.take(15) },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { onAdd(host) { host = "" } }),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Pill(stringResource(R.string.add), { onAdd(host) { host = "" } }, enabled = host.isNotBlank() && !state.busy)
                }
            }
        },
    )

    renaming?.let { u ->
        RenameDialog(u.stored.name ?: "", onDismiss = { renaming = null }) {
            renaming = null
            onRename(u.stored.airconId, it)
        }
    }
    forgetting?.let { u ->
        val name = displayName(state, u)
        AlertDialog(
            onDismissRequest = { forgetting = null },
            text = { Text(stringResource(if (u.stored.demo) R.string.forget_demo_confirm else R.string.forget_confirm, name)) },
            confirmButton = {
                TextButton({ forgetting = null; onForget(u.stored.airconId) }) { Text(stringResource(R.string.forget), color = c.danger) }
            },
            dismissButton = { TextButton({ forgetting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

// ---------- dialogs and gates ----------

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(40) },
                placeholder = { Text(stringResource(R.string.name_placeholder)) },
                singleLine = true,
            )
        },
        confirmButton = { TextButton({ onSave(name) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun ExactAlarmDialog(onAllow: () -> Unit, onSkip: () -> Unit) = AlertDialog(
    onDismissRequest = onSkip,
    title = { Text(stringResource(R.string.exact_alarm_title)) },
    text = { Text(stringResource(R.string.exact_alarm_text)) },
    confirmButton = { TextButton(onAllow) { Text(stringResource(R.string.exact_alarm_allow)) } },
    dismissButton = { TextButton(onSkip) { Text(stringResource(R.string.exact_alarm_skip)) } },
)

/** Asking for the local network permission: [denied] once the user said no to the prompt. */
class NetworkPermission(val denied: Boolean, val onAllow: () -> Unit, val onSettings: () -> Unit)

/** Shown where real units would be while the app may not use the local network (Android 17+). */
@Composable
private fun NetworkPermissionCard(permission: NetworkPermission) {
    val c = LocalAirColors.current
    Card(accent = c.cool.fill) {
        Heading(stringResource(R.string.permission_title))
        Hint(stringResource(R.string.permission_text))
        if (permission.denied) Text(stringResource(R.string.permission_denied), color = c.danger, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(stringResource(R.string.permission_allow), permission.onAllow, filled = c.cool.ink)
            if (permission.denied) Pill(stringResource(R.string.permission_settings), permission.onSettings)
        }
    }
}
