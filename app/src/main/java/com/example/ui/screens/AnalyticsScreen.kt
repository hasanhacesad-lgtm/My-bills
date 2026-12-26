package com.example.ui.screens

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import com.example.data.AnalyticsProjection
import com.example.data.CategoryAnalyticsGroup
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.FawateeriFormatters
import com.example.data.SpendingTrendPoint
import com.example.data.SpendingTrendSeries
import com.example.ui.components.LtrCurrencyValue
import com.example.ui.components.PeriodSegmentedToggle
import com.example.ui.components.StitchIcons
import com.example.ui.components.categoryAccentColor
import com.example.ui.components.categoryIcon
import com.example.ui.components.categoryLabel
import com.example.ui.theme.FawateeriThemeExtras
import com.example.ui.theme.RubikFontFamily
import com.example.ui.theme.buildLiraFallbackString
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val DOT_MATRIX_GLYPHS: Map<Char, List<String>> = mapOf(
    '0' to listOf(
        "0111110", "1111111", "1100011", "1100011", "1100011",
        "1100011", "1100011", "1100011", "1111111", "0111110",
    ),
    '1' to listOf(
        "0011100", "0111100", "1111100", "0001100", "0001100",
        "0001100", "0001100", "0001100", "1111111", "1111111",
    ),
    '2' to listOf(
        "0111110", "1111111", "1100011", "0000011", "0001110",
        "0011100", "0111000", "1110000", "1111111", "1111111",
    ),
    '3' to listOf(
        "0111110", "1111111", "0000011", "0000011", "0011110",
        "0011110", "0000011", "1100011", "1111111", "0111110",
    ),
    '4' to listOf(
        "0001110", "0011110", "0110110", "1100110", "1100110",
        "1111111", "1111111", "0000110", "0000110", "0000110",
    ),
    '5' to listOf(
        "1111111", "1111111", "1100000", "1111110", "1111111",
        "0000011", "0000011", "1100011", "1111111", "0111110",
    ),
    '6' to listOf(
        "0111110", "1111111", "1100000", "1100000", "1111110",
        "1111111", "1100011", "1100011", "1111111", "0111110",
    ),
    '7' to listOf(
        "1111111", "1111111", "0000011", "0000110", "0001100",
        "0001100", "0011000", "0011000", "0011000", "0011000",
    ),
    '8' to listOf(
        "0111110", "1111111", "1100011", "1100011", "0111110",
        "0111110", "1100011", "1100011", "1111111", "0111110",
    ),
    '9' to listOf(
        "0111110", "1111111", "1100011", "1100011", "1111111",
        "0111111", "0000011", "0000011", "1111111", "0111110",
    ),
    '%' to listOf(
        "1110001", "1110011", "1110110", "0001100", "0011000",
        "0011000", "0110000", "1100111", "1000111", "0000111",
    ),
)

@Composable
fun AnalyticsScreen(
    data: DashboardData,
    onPeriodSelected: (CyclePeriod) -> Unit,
    onBackToInvoices: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBackToInvoices)

    val analytics = data.analytics
    val extras = FawateeriThemeExtras.colors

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
        // Header matching Stitch analytics-monthly/code.html: "التحليلات" (Right) + Weekly/Monthly segmented pill (Left)
        item(key = "analytics_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.analytics_title),
                    style = MaterialTheme.typography.displayMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                PeriodSegmentedToggle(
                    selectedPeriod = data.selectedPeriod,
                    onPeriodSelected = onPeriodSelected,
                    tagPrefix = "analytics",
                    lightSurface = true,
                )
            }
        }

        // Swipeable 2-Slide Hero Carousel: Slide 0 = Highest Product Spend (Dot-Matrix), Slide 1 = Spending Trend
        item(key = "analytics_hero_carousel") {
            AnalyticsHeroCarousel(
                analytics = analytics,
                hasActiveCycle = data.hasActiveCycle,
            )
        }

        // Flat Borderless Category Breakdown ("الأصناف") matching Stitch analytics-monthly/code.html
        item(key = "analytics_categories_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.analytics_categories_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                LtrCurrencyValue(
                    symbol = "\u20BA",
                    value = formatAnalyticsMoney(analytics.totalSpendMinor),
                    symbolStyle = MaterialTheme.typography.bodySmall,
                    symbolColor = extras.charcoal,
                    valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("analytics_categories_total"),
                )
            }
        }

        if (analytics.categories.isEmpty() && analytics.unallocatedLegacyMinor <= 0L) {
            item(key = "analytics_empty_categories") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp)
                        .testTag("analytics_empty_state"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.analytics_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(R.string.analytics_empty_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            item(key = "analytics_categories_list") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("analytics_categories_list"),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    analytics.categories.forEachIndexed { index, group ->
                        FlatCategoryAnalyticsBlock(
                            group = group,
                            isPrimaryHighlight = index == 0,
                        )
                    }

                    if (analytics.unallocatedLegacyMinor > 0L && analytics.totalSpendMinor > 0L) {
                        UnallocatedLegacyBlock(
                            unallocatedMinor = analytics.unallocatedLegacyMinor,
                            totalSpendMinor = analytics.totalSpendMinor,
                        )
                    }
                }
            }
        }

        // Honest Non-TRY Foreign Currency Exclusion Disclosure (never converted or summed with TRY)
        if (analytics.excludedForeignCurrencies.isNotEmpty()) {
            item(key = "analytics_foreign_disclosure") {
                val subtotalsText = analytics.excludedForeignCurrencies.joinToString(" • ") { sub ->
                    "${sub.symbol}${FawateeriFormatters.formatMinorAmount(sub.amountMinor)}"
                }
                Text(
                    text = buildLiraFallbackString(
                        stringResource(R.string.other_currencies_excluded_prefix, subtotalsText)
                    ),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("analytics_excluded_currencies"),
                )
            }
        }

        item(key = "analytics_bottom_spacer") {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun AnalyticsHeroCarousel(
    analytics: AnalyticsProjection,
    hasActiveCycle: Boolean,
) {
    val pagerState = rememberPagerState(pageCount = { 2 })
    val scope = rememberCoroutineScope()
    val extras = FawateeriThemeExtras.colors

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HorizontalPager(
            state = pagerState,
            pageSpacing = 12.dp,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("analytics_hero_pager"),
        ) { page ->
            when (page) {
                0 -> TopProductHeroCard(
                    analytics = analytics,
                    hasActiveCycle = hasActiveCycle,
                )
                else -> SpendingTrendHeroCard(trend = analytics.spendingTrend)
            }
        }

        val topCd = stringResource(R.string.analytics_carousel_top_cd)
        val trendCd = stringResource(R.string.analytics_carousel_trend_cd)
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(topCd, trendCd).forEachIndexed { index, desc ->
                val isSelected = pagerState.currentPage == index
                val dotWidth by animateDpAsState(
                    targetValue = if (isSelected) 16.dp else 6.dp,
                    animationSpec = tween(160),
                    label = "analytics_dot_w_$index",
                )
                val dotColor by animateColorAsState(
                    targetValue = if (isSelected) MaterialTheme.colorScheme.onSurface else extras.muted,
                    animationSpec = tween(160),
                    label = "analytics_dot_c_$index",
                )
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable(role = Role.Tab) {
                            scope.launch { pagerState.animateScrollToPage(index) }
                        }
                        .semantics { contentDescription = desc }
                        .testTag("analytics_carousel_dot_$index"),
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
private fun DotGridHeroCardSurface(
    testTag: String,
    content: @Composable () -> Unit,
) {
    val extras = FawateeriThemeExtras.colors
    val onSurface = MaterialTheme.colorScheme.onSurface

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = extras.surfaceElevated,
        shadowElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Subtle dot-grid background matching Stitch .dot-grid-bg (12px spacing, 1px dot, rgba(13,13,13,0.045))
            Canvas(modifier = Modifier.matchParentSize()) {
                val spacingPx = 12.dp.toPx()
                val radiusPx = 1.dp.toPx()
                val dotColor = onSurface.copy(alpha = 0.045f)
                var y = spacingPx / 2f
                while (y < size.height) {
                    var x = spacingPx / 2f
                    while (x < size.width) {
                        drawCircle(color = dotColor, radius = radiusPx, center = Offset(x, y))
                        x += spacingPx
                    }
                    y += spacingPx
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun TopProductHeroCard(
    analytics: AnalyticsProjection,
    hasActiveCycle: Boolean,
) {
    val extras = FawateeriThemeExtras.colors
    val topProduct = analytics.topProduct
    val pctInt = topProduct?.shareOfTotalPercent?.roundToInt()?.coerceIn(0, 100) ?: 0

    DotGridHeroCardSurface(testTag = "analytics_top_product_card") {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top Row: Badge Pill ("الأعلى إنفاقاً") & Top Product Amount
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeroBadgePill(label = stringResource(R.string.analytics_top_spend_badge))

                LtrCurrencyValue(
                    symbol = "\u20BA",
                    value = formatAnalyticsMoney(topProduct?.amountMinor ?: 0L),
                    symbolStyle = MaterialTheme.typography.bodySmall,
                    symbolColor = extras.charcoal,
                    valueStyle = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("analytics_top_product_amount"),
                )
            }

            // Center Hero: Native 7x10 LED Dot-Matrix Percentage
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                DotMatrixPercentageCanvas(
                    percentage = pctInt,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(106.dp)
                        .testTag("analytics_dot_matrix"),
                )
            }

            // Bottom Insight: Product Name & Accurate Period-Specific Comparison Sentence
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (topProduct != null) {
                    Text(
                        text = topProduct.displayName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("analytics_top_product_name"),
                    )
                    Text(
                        text = buildTopProductInsightText(
                            displayName = topProduct.displayName,
                            sharePercent = pctInt,
                            deltaPercent = topProduct.deltaPercent,
                            period = analytics.period,
                            hasActiveCycle = hasActiveCycle,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("analytics_top_product_insight"),
                    )
                } else {
                    Text(
                        text = stringResource(R.string.analytics_empty_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("analytics_top_product_name"),
                    )
                    Text(
                        text = stringResource(R.string.analytics_no_comparison),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("analytics_top_product_insight"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SpendingTrendHeroCard(
    trend: SpendingTrendSeries,
) {
    val extras = FawateeriThemeExtras.colors
    val deltaText = trend.deltaPercent?.let { pct ->
        if (pct > 0) "+$pct%" else "$pct%"
    } ?: "—"

    val deltaColor = when {
        trend.deltaPercent == null -> MaterialTheme.colorScheme.onSurfaceVariant
        trend.deltaPercent > 0 -> MaterialTheme.colorScheme.primary
        else -> extras.charcoal
    }

    DotGridHeroCardSurface(testTag = "analytics_spending_trend_card") {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top Row: Badge Pill ("اتجاه الإنفاق") & Delta Pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeroBadgePill(label = stringResource(R.string.analytics_trend_badge))

                Surface(
                    shape = CircleShape,
                    color = extras.surfacePure,
                    shadowElevation = 1.dp,
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = deltaText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = deltaColor,
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                .testTag("analytics_trend_delta_pill"),
                        )
                    }
                }
            }

            // Current Cycle Spend & Elapsed Comparison Note
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LtrCurrencyValue(
                    symbol = "\u20BA",
                    value = formatAnalyticsMoney(trend.currentTotalMinor),
                    symbolStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    symbolColor = extras.charcoal,
                    valueStyle = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("analytics_trend_current_amount"),
                )

                val noteText = if (
                    trend.comparisonLabel != null &&
                    trend.previousComparableMinor != null &&
                    trend.previousComparableMinor > 0L
                ) {
                    "${trend.comparisonLabel} (\u20BA${formatAnalyticsMoney(trend.previousComparableMinor)})"
                } else {
                    stringResource(R.string.analytics_no_comparison)
                }

                Text(
                    text = buildLiraFallbackString(noteText),
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("analytics_trend_comparison_note"),
                )
            }

            // Native Spending Trend Line Chart (real cycles only; never fabricated)
            if (trend.points.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                        .testTag("analytics_trend_empty"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "—",
                        style = MaterialTheme.typography.headlineLarge,
                        color = extras.muted,
                    )
                }
            } else {
                SpendingTrendLineChart(
                    points = trend.points,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("analytics_trend_chart"),
                )
            }
        }
    }
}

@Composable
private fun HeroBadgePill(label: String) {
    val extras = FawateeriThemeExtras.colors
    Surface(
        shape = CircleShape,
        color = extras.surfacePure,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun DotMatrixPercentageCanvas(
    percentage: Int,
    modifier: Modifier = Modifier,
) {
    val safePct = percentage.coerceIn(0, 100)
    val label = "$safePct%"
    val onSurface = MaterialTheme.colorScheme.onSurface
    val primaryColor = MaterialTheme.colorScheme.primary
    val inactiveColor = onSurface.copy(alpha = 0.055f)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Canvas(
            modifier = modifier.semantics {
                contentDescription = label
            },
        ) {
            val chars = label.toCharArray()
            val cols = 7
            val rows = 10
            val gapSteps = 1.6f

            // Compute adaptive dot pitch so 1, 2, or 3 digits + '%' always fit with balanced margins
            val totalStepUnitsW = chars.size * (cols - 1) + (chars.size - 1) * gapSteps + 1.2f
            val totalStepUnitsH = (rows - 1) + 1.2f
            val stepPx = minOf(
                size.width / totalStepUnitsW,
                size.height / totalStepUnitsH,
                10.dp.toPx(),
            ).coerceAtLeast(2f)

            val charSpan = (cols - 1) * stepPx
            val charGap = gapSteps * stepPx
            val totalW = chars.size * charSpan + (chars.size - 1) * charGap
            val totalH = (rows - 1) * stepPx
            val startX = (size.width - totalW) / 2f
            val startY = (size.height - totalH) / 2f

            val activeRadius = stepPx * 0.435f
            val inactiveRadius = stepPx * 0.15f

            chars.forEachIndexed { idx, ch ->
                val grid = DOT_MATRIX_GLYPHS[ch] ?: DOT_MATRIX_GLYPHS['0']!!
                val isPct = ch == '%'
                val ox = startX + idx * (charSpan + charGap)
                for (r in 0 until rows) {
                    val rowStr = grid[r]
                    for (c in 0 until cols) {
                        val on = rowStr[c] == '1'
                        val cx = ox + c * stepPx
                        val cy = startY + r * stepPx
                        drawCircle(
                            color = if (on) {
                                if (isPct) primaryColor else onSurface
                            } else {
                                inactiveColor
                            },
                            radius = if (on) activeRadius else inactiveRadius,
                            center = Offset(cx, cy),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpendingTrendLineChart(
    points: List<SpendingTrendPoint>,
    modifier: Modifier = Modifier,
) {
    val extras = FawateeriThemeExtras.colors
    val primaryColor = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val onSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
    val textMeasurer = rememberTextMeasurer()

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val trendSummary = points.joinToString("، ") { pt ->
            "${pt.label}: \u20BA${FawateeriFormatters.formatExactMinor(pt.amountMinor)}"
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(96.dp)
                    .semantics { contentDescription = trendSummary },
            ) {
                if (points.isEmpty()) return@Canvas
                val w = size.width
                val h = size.height
                val padX = 28.dp.toPx()
                val topY = 24.dp.toPx()
                val botY = h - 16.dp.toPx()
                val plotW = (w - padX * 2f).coerceAtLeast(1f)
                val plotH = (botY - topY).coerceAtLeast(1f)

                val minVal = points.minOf { it.amountMinor }
                val maxVal = points.maxOf { it.amountMinor }
                val span = maxOf((maxVal - minVal).toDouble(), maxVal * 0.25, 1.0)
                val baseVal = minVal - span * 0.15

                val coords = points.mapIndexed { idx, pt ->
                    val x = if (points.size == 1) {
                        w / 2f
                    } else {
                        padX + (idx.toFloat() / (points.size - 1).toFloat()) * plotW
                    }
                    val norm = ((pt.amountMinor - baseVal) / (span * 1.25)).toFloat().coerceIn(0f, 1f)
                    val y = botY - norm * plotH
                    Offset(x, y) to pt
                }

                if (coords.size > 1) {
                    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 9f), 0f)
                    drawLine(
                        color = onSurface.copy(alpha = 0.08f),
                        start = Offset(padX, botY),
                        end = Offset(w - padX, botY),
                        strokeWidth = 1.dp.toPx(),
                        pathEffect = dashEffect,
                    )

                    // Historical segments in charcoal (#616161)
                    for (i in 0 until (coords.size - 2).coerceAtLeast(0)) {
                        drawLine(
                            color = onSurfaceVariant,
                            start = coords[i].first,
                            end = coords[i + 1].first,
                            strokeWidth = 2.5.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }

                    // Active current segment in #FF4F1F
                    drawLine(
                        color = primaryColor,
                        start = coords[coords.size - 2].first,
                        end = coords[coords.size - 1].first,
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                coords.forEachIndexed { idx, (offset, point) ->
                    val isCurrent = point.isCurrent || idx == coords.lastIndex
                    val dotColor = if (isCurrent) primaryColor else onSurfaceVariant
                    val dotRadius = if (isCurrent) 4.5.dp.toPx() else 3.5.dp.toPx()

                    if (isCurrent) {
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.18f),
                            radius = 7.5.dp.toPx(),
                            center = offset,
                        )
                    }
                    drawCircle(
                        color = dotColor,
                        radius = dotRadius,
                        center = offset,
                    )
                    drawCircle(
                        color = if (isCurrent) extras.surfacePure else extras.surfaceElevated,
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
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            color = if (isCurrent) primaryColor else onSurfaceVariant,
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                points.forEachIndexed { idx, pt ->
                    val isCurrent = pt.isCurrent || idx == points.lastIndex
                    Text(
                        text = pt.label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (isCurrent) primaryColor else MaterialTheme.colorScheme.onSurfaceVariant,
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

@Composable
private fun FlatCategoryAnalyticsBlock(
    group: CategoryAnalyticsGroup,
    isPrimaryHighlight: Boolean,
) {
    val extras = FawateeriThemeExtras.colors
    val accent = categoryAccentColor(group.category)
    val pctInt = group.shareOfTotalPercent.roundToInt().coerceIn(0, 100)
    val barFraction = (group.shareOfTotalPercent / 100.0).toFloat().coerceIn(0.03f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("analytics_category_${group.category.wireValue}"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Category Header Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = categoryIcon(group.category),
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = categoryLabel(group.category),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LtrCurrencyValue(
                        symbol = "\u20BA",
                        value = formatAnalyticsMoney(group.amountMinor),
                        symbolStyle = MaterialTheme.typography.bodySmall,
                        symbolColor = extras.charcoal,
                        valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        valueColor = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "$pctInt%",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = if (isPrimaryHighlight) extras.primaryDeep else extras.charcoal,
                    )
                }
            }
        }

        // Slim 6dp Proportional Bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(extras.surfaceSubtle),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(barFraction)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
        }

        // Indented Nested Product Lines (each shows % share of TOTAL spending)
        if (group.products.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 28.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                group.products.forEachIndexed { idx, product ->
                    val prodPctInt = product.shareOfTotalPercent.roundToInt().coerceIn(0, 100)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("analytics_product_${group.category.wireValue}_$idx"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = product.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                LtrCurrencyValue(
                                    symbol = "\u20BA",
                                    value = formatAnalyticsMoney(product.amountMinor),
                                    symbolStyle = MaterialTheme.typography.bodySmall,
                                    symbolColor = extras.charcoal,
                                    valueStyle = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                    valueColor = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "$prodPctInt%",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UnallocatedLegacyBlock(
    unallocatedMinor: Long,
    totalSpendMinor: Long,
) {
    val extras = FawateeriThemeExtras.colors
    val sharePct = ((unallocatedMinor.toDouble() / totalSpendMinor.toDouble()) * 100.0)
        .roundToInt()
        .coerceIn(0, 100)
    val barFraction = (unallocatedMinor.toDouble() / totalSpendMinor.toDouble()).toFloat().coerceIn(0.03f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("analytics_unallocated_legacy_row"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = StitchIcons.Category,
                    contentDescription = null,
                    tint = extras.muted,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.cat_unallocated),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LtrCurrencyValue(
                        symbol = "\u20BA",
                        value = formatAnalyticsMoney(unallocatedMinor),
                        symbolStyle = MaterialTheme.typography.bodySmall,
                        symbolColor = extras.charcoal,
                        valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                        valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "$sharePct%",
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = extras.charcoal,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape)
                .background(extras.surfaceSubtle),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(barFraction)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(extras.muted),
            )
        }
    }
}

private fun formatAnalyticsMoney(amountMinor: Long): String {
    return FawateeriFormatters.formatExactMinor(amountMinor)
}

private fun buildTopProductInsightText(
    displayName: String,
    sharePercent: Int,
    deltaPercent: Int?,
    period: CyclePeriod,
    hasActiveCycle: Boolean,
): String {
    val periodNoun = if (hasActiveCycle) {
        if (period == CyclePeriod.MONTHLY) "في هذه الدورة الشهرية" else "في هذه الدورة الأسبوعية"
    } else {
        if (period == CyclePeriod.MONTHLY) "هذا الشهر" else "هذا الأسبوع"
    }
    val prevPeriodNoun = if (hasActiveCycle) {
        "الدورة السابقة"
    } else {
        if (period == CyclePeriod.MONTHLY) "الشهر الماضي" else "الأسبوع الماضي"
    }
    return when {
        deltaPercent == null ->
            "أنفقت $sharePercent% من مصروفاتك على $displayName $periodNoun — لا توجد بيانات للمقارنة."
        deltaPercent > 0 ->
            "أنفقت $sharePercent% من مصروفاتك على $displayName $periodNoun، بزيادة $deltaPercent% مقارنة بالفترة المماثلة من $prevPeriodNoun."
        deltaPercent < 0 ->
            "أنفقت $sharePercent% من مصروفاتك على $displayName $periodNoun، بانخفاض ${abs(deltaPercent)}% مقارنة بالفترة المماثلة من $prevPeriodNoun."
        else ->
            "أنفقت $sharePercent% من مصروفاتك على $displayName $periodNoun، بمستوى مماثل للفترة المماثلة من $prevPeriodNoun."
    }
}
