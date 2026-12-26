package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.CyclePeriod
import com.example.data.FawateeriFormatters
import com.example.data.IncomeDeleteTarget
import com.example.data.IncomeRecord
import com.example.data.InvoiceDraftLogic
import com.example.data.MoneyParseResult
import com.example.ui.IncomeEntryDraftState
import com.example.ui.PendingIncomeStatusUiState
import com.example.ui.components.CircularHeaderIconButton
import com.example.ui.components.LtrCurrencyValue
import com.example.ui.components.SpendingMetricColumn
import com.example.ui.components.StitchIcons
import com.example.ui.theme.FawateeriThemeExtras
import com.example.ui.theme.buildLiraFallbackString
import com.example.ui.theme.currencyGlyphTextStyle

@Composable
fun IncomeEntryScreen(
    initialPeriod: CyclePeriod,
    todayExpensesMinor: Long,
    weekExpensesMinor: Long,
    monthExpensesMinor: Long,
    recentIncomes: List<IncomeRecord>,
    isSaving: Boolean,
    onBack: () -> Unit,
    onSaveIncome: (
        amount: Double,
        periodType: CyclePeriod,
        cycleLabel: String,
        cycleStartLabel: String,
        source: String?,
    ) -> Unit,
    onDeleteIncome: (String) -> Unit,
    modifier: Modifier = Modifier,
    externalDraft: IncomeEntryDraftState? = null,
    pendingIncomeStatus: PendingIncomeStatusUiState? = null,
    onAmountChanged: ((String) -> Unit)? = null,
    onPeriodChanged: ((CyclePeriod) -> Unit)? = null,
    onRetryPeriodOnly: (() -> Unit)? = null,
    onResolveConflictAsNew: (() -> Unit)? = null,
    onRestoreOriginalIncome: (() -> Unit)? = null,
    onDeleteIncomeTarget: ((IncomeDeleteTarget) -> Unit)? = null,
    currentTimeMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    BackHandler(onBack = onBack)

    val extras = FawateeriThemeExtras.colors
    // Evaluate current date fresh (never freeze a stale yesterday timestamp across midnight)
    // while honoring intendedRecordedAtMs when retrying an existing pending income operation (A04/A09).
    val displayNowMs = externalDraft?.intendedRecordedAtMs ?: currentTimeMsProvider()
    val todayFullArabic = FawateeriFormatters.formatArabicFullDate(displayNowMs)
    val todayShortArabic = FawateeriFormatters.formatArabicDayMonth(displayNowMs)

    var localPeriod by rememberSaveable { mutableStateOf(initialPeriod) }
    var localAmountText by rememberSaveable { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }
    var pendingDeleteRecord by remember { mutableStateOf<IncomeRecord?>(null) }

    val period = externalDraft?.period ?: localPeriod
    val amountText = externalDraft?.amountText ?: localAmountText

    val parsedMinor = (InvoiceDraftLogic.parsePositiveMoneyMinor(amountText) as? MoneyParseResult.Valid)
        ?.minorUnits ?: 0L

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Header matching Stitch income-entry/code.html: "الفواتير" + subtitle (Right) & circular white Close button (Left)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = stringResource(R.string.home_title),
                    style = MaterialTheme.typography.displayMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.home_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            CircularHeaderIconButton(
                icon = StitchIcons.Close,
                contentDescription = stringResource(R.string.close_cd),
                onClick = onBack,
                testTag = "income_back_button",
            )
        }

        if (pendingIncomeStatus != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = extras.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pending_income_status_banner"),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = pendingIncomeStatus.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("pending_income_status_text"),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (pendingIncomeStatus.canRetryPreferenceOnly && onRetryPeriodOnly != null) {
                            TextButton(
                                onClick = onRetryPeriodOnly,
                                enabled = !isSaving,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("retry_income_period_button"),
                            ) {
                                Text(
                                    text = stringResource(R.string.income_retry_period_action),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        if (pendingIncomeStatus.canRestoreOriginal && onRestoreOriginalIncome != null) {
                            TextButton(
                                onClick = onRestoreOriginalIncome,
                                enabled = !isSaving,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("restore_original_income_draft_button"),
                            ) {
                                Text(
                                    text = stringResource(R.string.conflict_restore_original_income),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        if (pendingIncomeStatus.canStartNewIncome && onResolveConflictAsNew != null) {
                            TextButton(
                                onClick = onResolveConflictAsNew,
                                enabled = !isSaving,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("resolve_income_conflict_button"),
                            ) {
                                Text(
                                    text = stringResource(R.string.income_start_new_action),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Dark Obsidian Live Preview Balance Card matching Stitch income-entry/code.html
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.navSurface,
            shadowElevation = 10.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("income_preview_card"),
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
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = stringResource(R.string.remaining_balance_label),
                            style = MaterialTheme.typography.bodySmall,
                            color = extras.muted,
                        )
                        Text(
                            text = stringResource(R.string.cycle_start_prefix, todayShortArabic),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = extras.muted,
                        )
                    }

                    Surface(
                        shape = CircleShape,
                        color = extras.charcoal,
                    ) {
                        Text(
                            text = stringResource(R.string.income_new_cycle_pill),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                LtrCurrencyValue(
                    symbol = "\u20BA",
                    value = FawateeriFormatters.formatExactMinor(parsedMinor),
                    symbolStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    symbolColor = extras.muted,
                    valueStyle = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                    valueColor = extras.surfacePure,
                    modifier = Modifier.testTag("income_preview_amount"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.income_amount_label),
                            style = MaterialTheme.typography.bodySmall,
                            color = extras.muted,
                        )
                        LtrCurrencyValue(
                            symbol = "\u20BA",
                            value = FawateeriFormatters.formatExactMinor(parsedMinor),
                            symbolStyle = MaterialTheme.typography.bodySmall,
                            symbolColor = extras.muted,
                            valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            valueColor = extras.surfacePure,
                        )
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
                            value = "0",
                            symbolStyle = MaterialTheme.typography.bodySmall,
                            symbolColor = extras.muted,
                            valueStyle = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            valueColor = extras.surfacePure,
                        )
                    }
                }

                // Independent Calendar Summaries preserved from real records
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SpendingMetricColumn(
                        label = stringResource(R.string.spending_today),
                        amountMinor = todayExpensesMinor,
                        modifier = Modifier.weight(1f),
                    )
                    SpendingMetricColumn(
                        label = stringResource(R.string.spending_this_week),
                        amountMinor = weekExpensesMinor,
                        modifier = Modifier.weight(1f),
                    )
                    SpendingMetricColumn(
                        label = stringResource(R.string.spending_this_month),
                        amountMinor = monthExpensesMinor,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // Soft Elevated Form Card matching Stitch income-entry/code.html
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.surfaceElevated,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.income_entry_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.income_entry_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Amount Input Pill (#FFFFFF rounded-24dp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = buildLiraFallbackString(stringResource(R.string.income_amount_input_label)),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = extras.surfacePure,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp),
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "\u20BA",
                                    style = currencyGlyphTextStyle(
                                        "\u20BA",
                                        MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                                    ),
                                    color = extras.muted,
                                )
                                Box(modifier = Modifier.weight(1f)) {
                                    if (amountText.isEmpty()) {
                                        Text(
                                            text = "0",
                                            style = MaterialTheme.typography.headlineLarge.copy(
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = extras.muted,
                                        )
                                    }
                                    BasicTextField(
                                        value = amountText,
                                        onValueChange = { raw ->
                                            if (isSaving) return@BasicTextField
                                            val bounded = raw.take(14)
                                            if (onAmountChanged != null) {
                                                onAmountChanged(bounded)
                                            } else {
                                                localAmountText = bounded
                                            }
                                            validationError = null
                                        },
                                        enabled = !isSaving,
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                        textStyle = MaterialTheme.typography.headlineLarge.copy(
                                            fontFeatureSettings = "tnum",
                                            color = MaterialTheme.colorScheme.onSurface,
                                        ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("income_amount_input"),
                                    )
                                }
                            }
                        }
                    }
                }

                // Full-width Segmented Cycle Period Toggle (#DEDEDA track, #0D0D0D active pill)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.income_cycle_type_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = CircleShape,
                        color = extras.surfaceSubtle,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            IncomePeriodOption(
                                label = stringResource(R.string.period_weekly),
                                selected = period == CyclePeriod.WEEKLY,
                                enabled = !isSaving,
                                onClick = {
                                    if (onPeriodChanged != null) {
                                        onPeriodChanged(CyclePeriod.WEEKLY)
                                    } else {
                                        localPeriod = CyclePeriod.WEEKLY
                                    }
                                },
                                tag = "income_entry_period_weekly",
                                modifier = Modifier.weight(1f),
                            )
                            IncomePeriodOption(
                                label = stringResource(R.string.period_monthly),
                                selected = period == CyclePeriod.MONTHLY,
                                enabled = !isSaving,
                                onClick = {
                                    if (onPeriodChanged != null) {
                                        onPeriodChanged(CyclePeriod.MONTHLY)
                                    } else {
                                        localPeriod = CyclePeriod.MONTHLY
                                    }
                                },
                                tag = "income_entry_period_monthly",
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // Read-Only Cycle Start Date (Today)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.income_cycle_start_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = todayFullArabic,
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("income_cycle_start_date"),
                    )
                }

                if (validationError != null) {
                    Text(
                        text = validationError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("income_validation_error"),
                    )
                }

                // Primary Confirm & Start Cycle CTA (#0D0D0D pill + #FF4F1F check_circle + white label)
                Button(
                    onClick = {
                        if (isSaving) return@Button
                        when (val res = InvoiceDraftLogic.parsePositiveMoneyMinor(amountText)) {
                            is MoneyParseResult.Invalid -> {
                                validationError = res.message
                            }
                            is MoneyParseResult.Valid -> {
                                validationError = null
                                val submitNowMs = externalDraft?.intendedRecordedAtMs ?: currentTimeMsProvider()
                                val submitShortArabic = FawateeriFormatters.formatArabicDayMonth(submitNowMs)
                                val finalAmount = InvoiceDraftLogic.minorUnitsToDouble(res.minorUnits)
                                val label = if (period == CyclePeriod.MONTHLY) {
                                    FawateeriFormatters.currentArabicMonthName(submitNowMs)
                                } else {
                                    submitShortArabic
                                }
                                onSaveIncome(
                                    finalAmount,
                                    period,
                                    label,
                                    submitShortArabic,
                                    null,
                                )
                            }
                        }
                    },
                    enabled = !isSaving,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = extras.navSurface,
                        contentColor = extras.surfacePure,
                        disabledContainerColor = extras.charcoal,
                        disabledContentColor = extras.muted,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .testTag("save_income_button"),
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = extras.surfacePure,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = StitchIcons.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = stringResource(R.string.income_save),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            )
                        }
                    }
                }
            }
        }

        // Recorded Incomes for Selected Period (preserves delete capability with explicit confirmation dialog)
        val filteredRecords = recentIncomes.filter { it.parsedPeriod() == period }
        if (filteredRecords.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.income_recent_records),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                filteredRecords.forEach { record ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = extras.surfaceElevated,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = record.cycleLabel,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = record.cycleStartLabel.ifBlank {
                                        FawateeriFormatters.formatArabicDayMonth(record.recordedAtMs)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                LtrCurrencyValue(
                                    symbol = "\u20BA",
                                    value = FawateeriFormatters.formatExactAmount(record.amount),
                                    symbolStyle = MaterialTheme.typography.labelMedium,
                                    symbolColor = extras.charcoal,
                                    valueStyle = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                                    valueColor = MaterialTheme.colorScheme.onSurface,
                                )
                                IconButton(
                                    onClick = {
                                        if (!isSaving) {
                                            pendingDeleteRecord = record
                                        }
                                    },
                                    enabled = !isSaving,
                                    modifier = Modifier.testTag("delete_income_${record.id}"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.income_delete_action),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    val recordToDelete = pendingDeleteRecord
    if (recordToDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteRecord = null },
            containerColor = extras.surfacePure,
            modifier = Modifier.testTag("income_delete_confirm_dialog"),
            title = { Text(stringResource(R.string.income_delete_title)) },
            text = {
                Text(
                    buildLiraFallbackString(
                        stringResource(
                            R.string.income_delete_confirm_body,
                            recordToDelete.cycleLabel,
                            FawateeriFormatters.formatExactAmount(recordToDelete.amount),
                        )
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (isSaving) return@TextButton
                        val target = recordToDelete
                        pendingDeleteRecord = null
                        val minor = InvoiceDraftLogic.doubleToExactMinorUnitsStrict(target.amount)
                            ?: InvoiceDraftLogic.doubleToMinorUnits(target.amount)
                            ?: 0L
                        val deleteTarget = IncomeDeleteTarget(
                            incomeId = target.id,
                            amountMinor = minor,
                            periodType = target.parsedPeriod(),
                            recordedAtMs = target.recordedAtMs,
                            cycleLabel = target.cycleLabel,
                        )
                        if (onDeleteIncomeTarget != null) {
                            onDeleteIncomeTarget(deleteTarget)
                        } else {
                            onDeleteIncome(target.id)
                        }
                    },
                    enabled = !isSaving,
                    modifier = Modifier.testTag("income_confirm_delete_button"),
                ) {
                    Text(
                        text = stringResource(R.string.income_delete_action),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteRecord = null },
                    modifier = Modifier.testTag("income_cancel_delete_button"),
                ) {
                    Text(stringResource(R.string.editor_cancel_cd))
                }
            },
        )
    }
}

@Composable
private fun IncomePeriodOption(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val extras = FawateeriThemeExtras.colors
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(if (selected) extras.navSurface else Color.Transparent)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) extras.surfacePure else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
