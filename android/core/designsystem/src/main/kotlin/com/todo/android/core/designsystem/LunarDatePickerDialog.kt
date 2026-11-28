package com.todo.android.core.designsystem

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.time.LocalDate

/**
 * 只选日期的月历弹窗，与 [DateTimePickerDialog] 共用同一套月历（含农历/节气/节日副标题）。
 *
 * 用于「改期」这类只换日期、保留原时间的场景；[initialDate] 为 null 时默认今天。
 */
@Composable
fun LunarDatePickerDialog(
    title: String,
    initialDate: LocalDate?,
    onDismiss: () -> Unit,
    onConfirm: (LocalDate) -> Unit,
) {
    val colors = TodoTheme.colors
    val today = remember { LocalDate.now() }
    val initial = initialDate ?: today

    var date by remember(initialDate) { mutableStateOf(initial) }
    var viewYear by remember(initialDate) { mutableIntStateOf(initial.year) }
    var viewMonth by remember(initialDate) { mutableIntStateOf(initial.monthValue) }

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

                Spacer(Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text("取消", style = Tokens.Type.section, color = colors.text2)
                    }
                    TextButton(onClick = { onConfirm(date) }) {
                        Text("确定", style = Tokens.Type.section, color = colors.primary)
                    }
                }
            }
        }
    }
}
