package com.todo.android.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 任意日期 + 任意分钟的时间选择对话框。
 *
 * 布局与 Windows 端 `DateTimePicker.svelte` 对齐：月历常驻，每格日期下方显示农历/节气/节日，
 * 选中日为实心圆、今天为描边圆；底部「时间」行打开表盘输入；「清除」回传 null 表示未设置。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateTimePickerDialog(
    title: String,
    initialIso: String?,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    val colors = TodoTheme.colors
    val nowMs = remember { TimeText.now() }
    val zone = remember { ZoneId.systemDefault() }
    val initial = remember(initialIso) { TimeText.localDateTime(initialIso) }
    val today = remember(nowMs, zone) { Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate() }

    var date by remember(initialIso) { mutableStateOf(initial?.toLocalDate() ?: today) }
    var hour by remember(initialIso) { mutableIntStateOf(initial?.hour ?: 9) }
    var minute by remember(initialIso) { mutableIntStateOf(initial?.minute ?: 0) }
    var viewYear by remember(initialIso) { mutableIntStateOf(date.year) }
    var viewMonth by remember(initialIso) { mutableIntStateOf(date.monthValue) }
    var timePickerOpen by remember { mutableStateOf(false) }

    fun showMonth(target: LocalDate) {
        viewYear = target.year
        viewMonth = target.monthValue
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(Tokens.Radius.lg), color = colors.card) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 340.dp)
                    .padding(16.dp),
            ) {
                Text(title, style = Tokens.Type.section, color = colors.text)

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val presets = listOf(
                        "今天" to today,
                        "明天" to today.plusDays(1),
                        "3 天后" to today.plusDays(3),
                        "下周" to today.plusWeeks(1),
                    )
                    presets.forEach { (label, value) ->
                        DateChip(
                            label = label,
                            selected = date == value,
                            onClick = {
                                date = value
                                showMonth(value)
                            },
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))
                MonthHeader(
                    year = viewYear,
                    month = viewMonth,
                    onPrevious = {
                        val target = LocalDate.of(viewYear, viewMonth, 1).minusMonths(1)
                        viewYear = target.year
                        viewMonth = target.monthValue
                    },
                    onNext = {
                        val target = LocalDate.of(viewYear, viewMonth, 1).plusMonths(1)
                        viewYear = target.year
                        viewMonth = target.monthValue
                    },
                    onToday = {
                        showMonth(today)
                        date = today
                    },
                )
                WeekdayHeader()
                MonthGrid(
                    viewYear = viewYear,
                    viewMonth = viewMonth,
                    selected = date,
                    today = today,
                    onPick = { picked ->
                        date = picked
                        if (picked.year != viewYear || picked.monthValue != viewMonth) {
                            showMonth(picked)
                        }
                    },
                )

                Spacer(Modifier.height(8.dp))
                PickerRow(label = "时间", value = TimeText.clock(hour, minute)) { timePickerOpen = true }

                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onConfirm(null) }) {
                        Text("清除", style = Tokens.Type.section, color = colors.danger)
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text("取消", style = Tokens.Type.section, color = colors.text2)
                    }
                    TextButton(onClick = { onConfirm(TimeText.isoAt(date, hour, minute)) }) {
                        Text("确定", style = Tokens.Type.section, color = colors.primary)
                    }
                }
            }
        }
    }

    if (timePickerOpen) {
        val timeState = rememberTimePickerState(initialHour = hour, initialMinute = minute, is24Hour = true)
        AlertDialog(
            onDismissRequest = { timePickerOpen = false },
            containerColor = colors.card,
            title = { Text("选择时间", style = Tokens.Type.pageTitle, color = colors.text) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    TimePicker(state = timeState)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        hour = timeState.hour
                        minute = timeState.minute
                        timePickerOpen = false
                    },
                ) {
                    Text("确定", style = Tokens.Type.section, color = colors.primary)
                }
            },
            dismissButton = {
                TextButton(onClick = { timePickerOpen = false }) { Text("取消", color = colors.text2) }
            },
        )
    }
}

@Composable
internal fun MonthHeader(
    year: Int,
    month: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onPrevious, modifier = Modifier.size(width = 36.dp, height = 32.dp)) {
            Text("‹", style = Tokens.Type.section, color = colors.text3)
        }
        Text(
            "${year}年${month}月",
            style = Tokens.Type.body.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onToday, modifier = Modifier.height(32.dp)) {
            Text("今天", style = Tokens.Type.chip, color = colors.primary)
        }
        TextButton(onClick = onNext, modifier = Modifier.size(width = 36.dp, height = 32.dp)) {
            Text("›", style = Tokens.Type.section, color = colors.text3)
        }
    }
}

@Composable
internal fun WeekdayHeader() {
    val colors = TodoTheme.colors
    Row(modifier = Modifier.fillMaxWidth()) {
        listOf("日", "一", "二", "三", "四", "五", "六").forEach { name ->
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text(name, style = Tokens.Type.meta, color = colors.text3)
            }
        }
    }
}

@Composable
internal fun MonthGrid(
    viewYear: Int,
    viewMonth: Int,
    selected: LocalDate,
    today: LocalDate,
    onPick: (LocalDate) -> Unit,
) {
    val first = LocalDate.of(viewYear, viewMonth, 1)
    // 周日开头：dayOfWeek.value 中周一=1 … 周日=7
    val start = first.minusDays((first.dayOfWeek.value % 7).toLong())
    Column {
        for (row in 0 until 6) {
            Row(modifier = Modifier.fillMaxWidth()) {
                for (col in 0 until 7) {
                    val day = start.plusDays((row * 7 + col).toLong())
                    DayCell(
                        day = day,
                        viewMonth = viewMonth,
                        selected = selected,
                        today = today,
                        onPick = onPick,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DayCell(
    day: LocalDate,
    viewMonth: Int,
    selected: LocalDate,
    today: LocalDate,
    onPick: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val isSelected = day == selected
    val isToday = day == today
    val outside = day.monthValue != viewMonth
    val label = remember(day) { LunarCalendar.cellLabel(day.year, day.monthValue, day.dayOfMonth) }

    Box(modifier = modifier.height(46.dp), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .then(
                    when {
                        isSelected -> Modifier.background(colors.primary)
                        isToday -> Modifier.border(1.dp, colors.primary, CircleShape)
                        else -> Modifier
                    },
                )
                .clickable(onClick = { onPick(day) }),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    day.dayOfMonth.toString(),
                    style = Tokens.Type.body.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = when {
                        isSelected -> colors.onPrimary
                        outside -> colors.text3.copy(alpha = 0.5f)
                        else -> colors.text
                    },
                )
                val sub = label
                if (sub != null) {
                    Text(
                        sub.text,
                        style = Tokens.Type.meta.copy(fontSize = 9.sp, lineHeight = 11.sp),
                        color = lunarSubColor(sub, colors, isSelected, outside),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun lunarSubColor(
    label: LunarCalendar.CellLabel,
    colors: TodoColors,
    selected: Boolean,
    outside: Boolean,
): Color = when {
    selected -> colors.onPrimary.copy(alpha = 0.85f)
    outside -> colors.text3.copy(alpha = 0.4f)
    label.tone == LunarCalendar.Tone.TERM || label.tone == LunarCalendar.Tone.MONTH -> colors.primary
    label.tone == LunarCalendar.Tone.FESTIVAL -> colors.warningFg
    else -> colors.text3
}

@Composable
internal fun DateChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .background(if (selected) colors.primary50 else colors.card)
            .border(
                width = 1.dp,
                color = if (selected) colors.primary else colors.border2,
                shape = RoundedCornerShape(Tokens.Radius.sm),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Tokens.Type.chip.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            color = if (selected) colors.primary else colors.text2,
        )
    }
}

@Composable
private fun PickerRow(label: String, value: String, onClick: () -> Unit) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.sm))
            .border(1.dp, colors.border2, RoundedCornerShape(Tokens.Radius.sm))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Tokens.Type.body, color = colors.text3, modifier = Modifier.width(48.dp))
        Text(
            value,
            style = Tokens.Type.body.copy(fontWeight = FontWeight.Medium),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        Text("修改", style = Tokens.Type.chip, color = colors.primary)
    }
}
