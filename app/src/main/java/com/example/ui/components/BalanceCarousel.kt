package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.FawateeriFormatters
import com.example.data.IncomePoint
import com.example.ui.theme.FawateeriThemeExtras
import com.example.ui.theme.RubikFontFamily
import com.example.ui.theme.buildLiraFallbackString
import com.example.ui.theme.currencyGlyphTextStyle
import kotlinx.coroutines.launch

@Composable
fun BalanceIncomeCarousel(
    data: DashboardData,
    onPeriodSelected: (CyclePeriod) -> Unit,
    onAddIncomeClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pagerState = rememberPagerState(pageCount = { 2 })
    val scope = rememberCoroutineScope()
    val extras = FawateeriThemeExtras.colors

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HorizontalPager(
            state = pagerState,
            pageSpacing = 12.dp,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("balance_income_carousel"),
        ) { page ->
            when (page) {
                0 -> CurrentBalanceCard(
                    data = data,
                    onPeriodSelected = onPeriodSelected,
                    onAddIncomeClick = onAddIncomeClick,
                )
                else -> IncomeHistoryCard(
                    data = data,
                    onPeriodSelected = onPeriodSelected,
                )
            }
        }

        // Subtle Two-Dot Page Indicator
        val balanceCd = stringResource(R.string.carousel_balance_cd)
        val historyCd = stringResource(R.string.carousel_history_cd)
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(balanceCd, historyCd).forEachIndexed { index, desc ->
                val isSelected = pagerState.currentPage == index
                val dotWidth by animateDpAsState(
                    targetValue = if (isSelected) 16.dp else 6.dp,
                    animationSpec = tween(160),
                    label = "dot_width_$index",
                )
                val dotColor by animateColorAsState(
                    targetValue = if (isSelected) MaterialTheme.colorScheme.onSurface else extras.muted,
                    animationSpec = tween(160),
                    label = "dot_color_$index",
                )
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(role = Role.Tab) {
                            scope.launch { pagerState.animateScrollToPage(index) }
                        }
                        .semantics { contentDescription = desc }
                        .testTag("carousel_dot_$index"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(dotWidth)
                            .height(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun CurrentBalanceCard(
    data: DashboardData,
    onPeriodSelected: (CyclePeriod) -> Unit,
    onAddIncomeClick: () -> Unit,
) {
    val extras = FawateeriThemeExtras.colors

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = extras.navSurface,
        shadowElevation = 10.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("current_balance_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top Row: Balance Label + Explicit Cycle Start Date (or No-Cycle Notice) & Weekly/Monthly Selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.remaining_balance_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                    )
                    Text(
                        text = if (data.hasActiveCycle && data.incomeHistory.cycleStartLabel != null) {
                            stringResource(
                                R.string.cycle_start_prefix,
                                data.incomeHistory.cycleStartLabel,
                            )
                        } else {
                            stringResource(R.string.cycle_no_active)
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = extras.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("cycle_status_label"),
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                PeriodSegmentedToggle(
                    selectedPeriod = data.selectedPeriod,
                    onPeriodSelected = onPeriodSelected,
                    tagPrefix = "balance",
                )
            }

            // Hero Remaining Balance (TRY) & Add New Income Action
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (data.hasActiveCycle) {
                    LtrCurrencyValue(
                        symbol = "\u20BA",
                        value = FawateeriFormatters.formatExactMinor(data.remainingBalanceMinor),
                        symbolStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        symbolColor = extras.muted,
                        valueStyle = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                        valueColor = if (data.remainingBalanceMinor < 0L) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            extras.surfacePure
                        },
                        modifier = Modifier.testTag("hero_remaining_balance"),
                    )
                } else {
                    Text(
                        text = "—",
                        style = MaterialTheme.typography.displayLarge,
                        color = extras.muted,
                        modifier = Modifier.testTag("hero_remaining_balance"),
                    )
                }

                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onAddIncomeClick)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag("add_new_income_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = StitchIcons.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.add_new_income),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            // Secondary Row: Cycle Income & Cycle Expenses (TRY)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.income_amount_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                    )
                    if (data.hasActiveCycle) {
                        LtrCurrencyValue(
                            symbol = "\u20BA",
                            value = FawateeriFormatters.formatExactMinor(data.cycleIncomeMinor),
                            symbolStyle = MaterialTheme.typography.bodySmall,
                            symbolColor = extras.muted,
                            valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            valueColor = extras.surfacePure,
                            modifier = Modifier.testTag("cycle_income_value"),
                        )
                    } else {
                        Text(
                            text = "—",
                            style = MaterialTheme.typography.titleMedium,
                            color = extras.muted,
                            modifier = Modifier.testTag("cycle_income_value"),
                        )
                    }
                }

                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    Text(
                        text = stringResource(R.string.total_expenses_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                    )
                    LtrCurrencyValue(
                        symbol = "\u20BA",
                        value = FawateeriFormatters.formatExactMinor(data.cycleExpensesMinor),
                        symbolStyle = MaterialTheme.typography.bodySmall,
                        symbolColor = extras.muted,
                        valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        valueColor = extras.surfacePure,
                        modifier = Modifier.testTag("cycle_expenses_value"),
                    )
                }
            }

            // Three Independent Calendar Spending Summaries: Today, This Week, This Month (TRY)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SpendingMetricColumn(
                    label = stringResource(R.string.spending_today),
                    amountMinor = data.todayExpensesMinor,
                    testTag = "summary_today_value",
                    modifier = Modifier.weight(1f),
                )
                SpendingMetricColumn(
                    label = stringResource(R.string.spending_this_week),
                    amountMinor = data.weekExpensesMinor,
                    testTag = "summary_week_value",
                    modifier = Modifier.weight(1f),
                )
                SpendingMetricColumn(
                    label = stringResource(R.string.spending_this_month),
                    amountMinor = data.monthExpensesMinor,
                    testTag = "summary_month_value",
                    modifier = Modifier.weight(1f),
                )
            }

            // Compact Non-TRY Currency Disclosure (shown ONLY when non-TRY invoices exist; never summed with TRY)
            if (data.otherCurrencyTotals.isNotEmpty()) {
                val subtotalsText = data.otherCurrencyTotals.joinToString(" • ") { sub ->
                    "${sub.symbol}${FawateeriFormatters.formatMinorAmount(sub.amountMinor)}"
                }
                Text(
                    text = buildLiraFallbackString(
                        stringResource(R.string.other_currencies_excluded_prefix, subtotalsText)
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = extras.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("other_currencies_disclosure"),
                )
            }
        }
    }
}

@Composable
fun SpendingMetricColumn(
    label: String,
    amountMinor: Long,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    val extras = FawateeriThemeExtras.colors
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = extras.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        LtrCurrencyValue(
            symbol = "\u20BA",
            value = FawateeriFormatters.formatExactMinor(amountMinor),
            symbolStyle = MaterialTheme.typography.bodySmall,
            symbolColor = extras.muted,
            valueStyle = MaterialTheme.typography.labelLarge.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            valueColor = extras.surfacePure,
            modifier = if (testTag != null) Modifier.testTag(testTag) else Modifier,
        )
    }
}

@Composable
private fun IncomeHistoryCard(
    data: DashboardData,
    onPeriodSelected: (CyclePeriod) -> Unit,
) {
    val extras = FawateeriThemeExtras.colors
    val history = data.incomeHistory

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = extras.navSurface,
        shadowElevation = 10.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("income_history_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top Row: Title + Subtitle + Consistent Weekly/Monthly Selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.income_history_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = extras.surfacePure,
                    )
                    Text(
                        text = buildLiraFallbackString(
                            if (data.selectedPeriod == CyclePeriod.MONTHLY) {
                                stringResource(R.string.income_history_monthly_subtitle)
                            } else {
                                stringResource(R.string.income_history_weekly_subtitle)
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                PeriodSegmentedToggle(
                    selectedPeriod = data.selectedPeriod,
                    onPeriodSelected = onPeriodSelected,
                    tagPrefix = "history",
                )
            }

            if (!history.hasHistory) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp)
                        .testTag("income_history_empty_state"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "—",
                        style = MaterialTheme.typography.displayMedium,
                        color = extras.muted,
                    )
                    Text(
                        text = stringResource(R.string.income_history_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                // Current vs Previous Comparable Income + Delta Pill
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LtrCurrencyValue(
                            symbol = "\u20BA",
                            value = FawateeriFormatters.formatExactMinor(history.currentIncomeMinor),
                            symbolStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            symbolColor = extras.muted,
                            valueStyle = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                            valueColor = extras.surfacePure,
                            modifier = Modifier.testTag("income_history_current_amount"),
                        )
                        Text(
                            text = buildLiraFallbackString(
                                if (history.previousIncomeMinor != null && history.previousIncomeMinor > 0L) {
                                    stringResource(
                                        R.string.previous_cycle_prefix,
                                        FawateeriFormatters.formatExactMinor(history.previousIncomeMinor),
                                    )
                                } else {
                                    stringResource(R.string.previous_cycle_empty)
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = extras.muted,
                            modifier = Modifier.testTag("income_history_previous_label"),
                        )
                    }

                    val deltaText = history.deltaPercent?.let { pct ->
                        if (pct > 0) "+$pct%" else "$pct%"
                    } ?: "—"

                    Surface(
                        shape = CircleShape,
                        color = extras.charcoal,
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = deltaText,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = if (history.deltaPercent != null) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    extras.muted
                                },
                                modifier = Modifier
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                                    .testTag("income_history_delta_pill"),
                            )
                        }
                    }
                }

                // Income Trend Line Chart (real records only)
                IncomeTrendLineChart(
                    points = history.points,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
fun PeriodSegmentedToggle(
    selectedPeriod: CyclePeriod,
    onPeriodSelected: (CyclePeriod) -> Unit,
    tagPrefix: String,
    modifier: Modifier = Modifier,
    lightSurface: Boolean = false,
) {
    val extras = FawateeriThemeExtras.colors
    Surface(
        shape = CircleShape,
        color = if (lightSurface) extras.surfaceSubtle else extras.charcoal,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PeriodPillButton(
                text = stringResource(R.string.period_weekly),
                selected = selectedPeriod == CyclePeriod.WEEKLY,
                onClick = { onPeriodSelected(CyclePeriod.WEEKLY) },
                tag = "${tagPrefix}_period_weekly",
                lightSurface = lightSurface,
            )
            PeriodPillButton(
                text = stringResource(R.string.period_monthly),
                selected = selectedPeriod == CyclePeriod.MONTHLY,
                onClick = { onPeriodSelected(CyclePeriod.MONTHLY) },
                tag = "${tagPrefix}_period_monthly",
                lightSurface = lightSurface,
            )
        }
    }
}

@Composable
private fun PeriodPillButton(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
    lightSurface: Boolean,
) {
    val extras = FawateeriThemeExtras.colors
    val targetBg = when {
        selected && lightSurface -> extras.navSurface
        selected && !lightSurface -> extras.surfacePure
        else -> Color.Transparent
    }
    val targetText = when {
        selected && lightSurface -> extras.surfacePure
        selected && !lightSurface -> MaterialTheme.colorScheme.onSurface
        lightSurface -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> extras.muted
    }

    val bgColor by animateColorAsState(
        targetValue = targetBg,
        animationSpec = tween(140),
        label = "pill_bg_$tag",
    )
    val textColor by animateColorAsState(
        targetValue = targetText,
        animationSpec = tween(140),
        label = "pill_text_$tag",
    )

    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(bgColor)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
        )
    }
}

@Composable
fun LtrCurrencyValue(
    symbol: String,
    value: String,
    symbolStyle: TextStyle,
    symbolColor: Color,
    valueStyle: TextStyle,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = symbol,
                style = currencyGlyphTextStyle(symbol, symbolStyle),
                color = symbolColor,
            )
            Text(text = value, style = valueStyle, color = valueColor)
        }
    }
}

@Composable
private fun IncomeTrendLineChart(
    points: List<IncomePoint>,
    modifier: Modifier = Modifier,
) {
    val extras = FawateeriThemeExtras.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val textMeasurer = rememberTextMeasurer()

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val chartSummary = points.joinToString("، ") { pt ->
            "${pt.label}: \u20BA${FawateeriFormatters.formatExactMinor(pt.amountMinor)}"
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(94.dp)
                    .semantics { contentDescription = chartSummary },
            ) {
                val w = size.width
                val h = size.height
                val padX = 28.dp.toPx()
                val padTop = 24.dp.toPx()
                val padBottom = 14.dp.toPx()
                val plotW = (w - padX * 2f).coerceAtLeast(1f)
                val plotH = (h - padTop - padBottom).coerceAtLeast(1f)

                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 12f), 0f)
                listOf(padTop, padTop + plotH * 0.5f, padTop + plotH).forEach { gy ->
                    drawLine(
                        color = Color(0xFF616161).copy(alpha = 0.28f),
                        start = Offset(10.dp.toPx(), gy),
                        end = Offset(w - 10.dp.toPx(), gy),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dashEffect,
                    )
                }

                if (points.isEmpty()) return@Canvas

                val minVal = points.minOf { it.amountMinor }
                val maxVal = points.maxOf { it.amountMinor }
                val span = (maxVal - minVal).coerceAtLeast(1L)

                val coords = points.mapIndexed { idx, pt ->
                    val x = if (points.size == 1) {
                        w / 2f
                    } else {
                        padX + (idx.toFloat() / (points.size - 1).toFloat()) * plotW
                    }
                    val norm = if (maxVal == minVal) 0.5f else ((pt.amountMinor - minVal).toFloat() / span.toFloat())
                    val y = padTop + (1f - norm) * plotH
                    Offset(x, y) to pt
                }

                // Historical segments (#A0A09C)
                for (i in 0 until (coords.size - 2).coerceAtLeast(0)) {
                    drawLine(
                        color = extras.muted,
                        start = coords[i].first,
                        end = coords[i + 1].first,
                        strokeWidth = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // Active latest segment (#FF4F1F)
                if (coords.size >= 2) {
                    drawLine(
                        color = primaryColor,
                        start = coords[coords.size - 2].first,
                        end = coords[coords.size - 1].first,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                coords.forEachIndexed { idx, (offset, point) ->
                    val isCurrent = idx == coords.lastIndex
                    val dotColor = if (isCurrent) primaryColor else extras.muted
                    val dotRadius = if (isCurrent) 4.5.dp.toPx() else 3.2.dp.toPx()

                    if (isCurrent) {
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.22f),
                            radius = 8.5.dp.toPx(),
                            center = offset,
                        )
                    }
                    drawCircle(
                        color = dotColor,
                        radius = dotRadius,
                        center = offset,
                    )
                    drawCircle(
                        color = extras.navSurface,
                        radius = dotRadius + 0.75.dp.toPx(),
                        center = offset,
                        style = Stroke(width = 1.5.dp.toPx()),
                    )

                    val labelStr = FawateeriFormatters.formatExactMinor(point.amountMinor)
                    val measured = textMeasurer.measure(
                        text = labelStr,
                        style = TextStyle(
                            fontFamily = RubikFontFamily,
                            fontSize = 10.sp,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isCurrent) extras.surfacePure else extras.muted,
                            fontFeatureSettings = "tnum",
                        ),
                    )
                    val textX = (offset.x - measured.size.width / 2f)
                        .coerceIn(2f, (w - measured.size.width - 2f).coerceAtLeast(2f))
                    val textY = (offset.y - dotRadius - measured.size.height - 5.dp.toPx())
                        .coerceAtLeast(0f)
                    drawText(
                        textLayoutResult = measured,
                        topLeft = Offset(textX, textY),
                    )
                }
            }

            if (points.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    points.forEachIndexed { idx, pt ->
                        val isCurrent = idx == points.lastIndex
                        Text(
                            text = pt.label,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (isCurrent) primaryColor else extras.muted,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}
