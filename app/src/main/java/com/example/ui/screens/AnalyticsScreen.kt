package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.CyclePeriod
import com.example.data.FawateeriFormatters
import com.example.ui.CategorySpendSummary
import com.example.ui.DailySpendBar
import com.example.ui.DashboardData
import com.example.ui.components.LtrCurrencyValue
import com.example.ui.components.PeriodSegmentedToggle
import com.example.ui.components.categoryAccentColor
import com.example.ui.components.categoryIcon
import com.example.ui.components.categoryLabel
import com.example.ui.theme.FawateeriThemeExtras
import kotlin.math.roundToInt

@Composable
fun AnalyticsScreen(
    data: DashboardData,
    onPeriodSelected: (CyclePeriod) -> Unit,
    onBackToInvoices: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBackToInvoices)

    val extras = FawateeriThemeExtras.colors
    val remainingPercent = if (data.cycleIncome > 0.0) {
        ((data.remainingBalance / data.cycleIncome) * 100.0).roundToInt().coerceIn(-99, 100)
    } else {
        0
    }
    val avgInvoice = if (data.allInvoices.isNotEmpty()) {
        data.allInvoices.sumOf { it.amount } / data.allInvoices.size
    } else {
        0.0
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("analytics_screen"),
        contentPadding = PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = 12.dp,
            bottom = 120.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Header
        item(key = "analytics_header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.analytics_title),
                    style = MaterialTheme.typography.displayMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.analytics_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Obsidian Summary Card
        item(key = "analytics_hero") {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = extras.navSurface,
                shadowElevation = 10.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.analytics_total_spent),
                                style = MaterialTheme.typography.bodySmall,
                                color = extras.muted,
                            )
                            Text(
                                text = stringResource(
                                    R.string.cycle_start_prefix,
                                    data.incomeHistory.cycleStartLabel,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = extras.muted,
                            )
                        }
                        PeriodSegmentedToggle(
                            selectedPeriod = data.selectedPeriod,
                            onPeriodSelected = onPeriodSelected,
                            tagPrefix = "analytics",
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LtrCurrencyValue(
                            symbol = "₺",
                            value = FawateeriFormatters.formatDecimalAmount(data.cycleExpenses),
                            symbolStyle = MaterialTheme.typography.labelLarge,
                            symbolColor = extras.muted,
                            valueStyle = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                            valueColor = extras.surfacePure,
                        )
                        Surface(
                            shape = CircleShape,
                            color = extras.charcoal,
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = stringResource(R.string.analytics_savings_rate),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extras.muted,
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Text(
                                        text = "$remainingPercent%",
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.analytics_avg_invoice),
                                style = MaterialTheme.typography.bodySmall,
                                color = extras.muted,
                            )
                            LtrCurrencyValue(
                                symbol = "₺",
                                value = FawateeriFormatters.formatDecimalAmount(avgInvoice),
                                symbolStyle = MaterialTheme.typography.bodySmall,
                                symbolColor = extras.muted,
                                valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                valueColor = extras.surfacePure,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            horizontalAlignment = Alignment.End,
                        ) {
                            Text(
                                text = stringResource(R.string.analytics_invoice_total_count),
                                style = MaterialTheme.typography.bodySmall,
                                color = extras.muted,
                            )
                            Text(
                                text = "${data.allInvoices.size}",
                                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                color = extras.surfacePure,
                            )
                        }
                    }
                }
            }
        }

        // Category Distribution Donut & Breakdown
        item(key = "category_breakdown") {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = extras.surfaceElevated,
                shadowElevation = 2.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Text(
                        text = stringResource(R.string.analytics_by_category),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )

                    if (data.categoryBreakdown.isEmpty()) {
                        Text(
                            text = stringResource(R.string.empty_invoices_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        CategoryDonutChart(
                            items = data.categoryBreakdown,
                            totalAmount = data.cycleExpenses,
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            data.categoryBreakdown.forEach { item ->
                                CategoryBreakdownRow(item = item)
                            }
                        }
                    }
                }
            }
        }

        // Daily Spending Bar Chart
        item(key = "daily_trend") {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = extras.surfaceElevated,
                shadowElevation = 2.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.analytics_daily_trend),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    DailySpendingChart(bars = data.dailyTrend)
                }
            }
        }

        item(key = "analytics_spacer") {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun CategoryDonutChart(
    items: List<CategorySpendSummary>,
    totalAmount: Double,
) {
    val extras = FawateeriThemeExtras.colors
    val colors = items.map { categoryAccentColor(it.category) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(170.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(160.dp)) {
            val strokeWidth = 22.dp.toPx()
            val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
            val topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f)

            drawArc(
                color = extras.surfaceSubtle,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth),
            )

            var startAngle = -90f
            items.forEachIndexed { idx, summary ->
                val sweep = (summary.percentage * 360f).coerceAtLeast(4f)
                drawArc(
                    color = colors[idx],
                    startAngle = startAngle,
                    sweepAngle = (sweep - 2f).coerceAtLeast(2f),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Butt),
                )
                startAngle += sweep
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.analytics_total_spent),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LtrCurrencyValue(
                symbol = "₺",
                value = FawateeriFormatters.formatWholeAmount(totalAmount),
                symbolStyle = MaterialTheme.typography.labelMedium,
                symbolColor = MaterialTheme.colorScheme.onSurfaceVariant,
                valueStyle = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                valueColor = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun CategoryBreakdownRow(
    item: CategorySpendSummary,
) {
    val extras = FawateeriThemeExtras.colors
    val accent = categoryAccentColor(item.category)
    val pctInt = (item.percentage * 100f).roundToInt()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(extras.surfacePure),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = categoryIcon(item.category),
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = categoryLabel(item.category),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "$pctInt%",
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            LtrCurrencyValue(
                symbol = "₺",
                value = FawateeriFormatters.formatDecimalAmount(item.amount),
                symbolStyle = MaterialTheme.typography.labelSmall,
                symbolColor = MaterialTheme.colorScheme.onSurfaceVariant,
                valueStyle = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                valueColor = MaterialTheme.colorScheme.onSurface,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(CircleShape)
                .background(extras.surfaceSubtle),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(item.percentage.coerceIn(0.04f, 1f))
                    .height(7.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
        }
    }
}

@Composable
private fun DailySpendingChart(
    bars: List<DailySpendBar>,
) {
    val extras = FawateeriThemeExtras.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val maxVal = bars.maxOfOrNull { it.amount }?.coerceAtLeast(1.0) ?: 1.0

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(110.dp),
            ) {
                if (bars.isEmpty()) return@Canvas
                val slotW = size.width / bars.size
                val barW = (slotW * 0.42f).coerceAtMost(32.dp.toPx())
                val maxBarH = size.height - 8.dp.toPx()

                bars.forEachIndexed { idx, bar ->
                    val ratio = (bar.amount / maxVal).toFloat().coerceIn(0f, 1f)
                    val barH = (ratio * maxBarH).coerceAtLeast(6.dp.toPx())
                    val left = idx * slotW + (slotW - barW) / 2f
                    val top = size.height - barH
                    val isToday = idx == bars.lastIndex
                    drawRoundRect(
                        color = if (isToday) primaryColor else extras.navSurface,
                        topLeft = Offset(left, top),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                bars.forEachIndexed { idx, bar ->
                    val isToday = idx == bars.lastIndex
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = bar.label,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = if (isToday) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (isToday) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = FawateeriFormatters.formatWholeAmount(bar.amount),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}
