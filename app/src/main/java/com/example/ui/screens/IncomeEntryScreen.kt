package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.CyclePeriod
import com.example.data.FawateeriFormatters
import com.example.data.IncomeRecord
import com.example.ui.components.CircularHeaderIconButton
import com.example.ui.components.LtrCurrencyValue
import com.example.ui.components.PeriodSegmentedToggle
import com.example.ui.theme.FawateeriThemeExtras

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IncomeEntryScreen(
    initialPeriod: CyclePeriod,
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
) {
    BackHandler(onBack = onBack)

    val extras = FawateeriThemeExtras.colors
    var period by rememberSaveable { mutableStateOf(initialPeriod) }
    var amountText by rememberSaveable { mutableStateOf("") }
    var cycleLabel by rememberSaveable {
        mutableStateOf(
            if (initialPeriod == CyclePeriod.MONTHLY) FawateeriFormatters.currentArabicMonthName()
            else "الحالي"
        )
    }
    var source by rememberSaveable { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }

    val amountInvalidErr = stringResource(R.string.validation_amount_invalid)
    val cycleRequiredErr = stringResource(R.string.validation_cycle_required)

    val parsedAmount = amountText.replace(",", ".").toDoubleOrNull() ?: 0.0

    val suggestedLabels = remember(period) {
        if (period == CyclePeriod.MONTHLY) {
            listOf("يناير", "فبراير", "مارس", "أكتوبر", "نوفمبر", "ديسمبر")
        } else {
            listOf("الأسبوع ١", "الأسبوع ٢", "الأسبوع ٣", "الأسبوع ٤", "الحالي")
        }
    }

    val textFieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = extras.surfacePure,
        unfocusedContainerColor = extras.surfacePure,
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = extras.surfaceSubtle,
        focusedTextColor = MaterialTheme.colorScheme.onSurface,
        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CircularHeaderIconButton(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.back_cd),
                onClick = onBack,
                testTag = "income_back_button",
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.income_entry_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.income_entry_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Obsidian Live Income Preview Card
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.navSurface,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.income_cycle_type_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                    )
                    PeriodSegmentedToggle(
                        selectedPeriod = period,
                        onPeriodSelected = { next ->
                            period = next
                            cycleLabel = if (next == CyclePeriod.MONTHLY) {
                                FawateeriFormatters.currentArabicMonthName()
                            } else {
                                "الحالي"
                            }
                        },
                        tagPrefix = "income_entry",
                    )
                }

                LtrCurrencyValue(
                    symbol = "₺",
                    value = FawateeriFormatters.formatWholeAmount(parsedAmount),
                    symbolStyle = MaterialTheme.typography.labelLarge,
                    symbolColor = extras.muted,
                    valueStyle = MaterialTheme.typography.displayLarge.copy(fontFeatureSettings = "tnum"),
                    valueColor = extras.surfacePure,
                )

                Text(
                    text = if (period == CyclePeriod.MONTHLY) {
                        "دورة شهرية • ${cycleLabel.ifBlank { "—" }}"
                    } else {
                        "دورة أسبوعية • ${cycleLabel.ifBlank { "—" }}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        // Form Card
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.surfaceElevated,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { raw ->
                        amountText = raw.filter { it.isDigit() || it == '.' || it == ',' }.take(12)
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.income_amount_input_label)) },
                    placeholder = { Text("10000") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(16.dp),
                    colors = textFieldColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("income_amount_input"),
                )

                OutlinedTextField(
                    value = cycleLabel,
                    onValueChange = {
                        cycleLabel = it.take(40)
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.income_cycle_name_label)) },
                    placeholder = { Text(stringResource(R.string.income_cycle_name_placeholder)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = textFieldColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("income_cycle_input"),
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    suggestedLabels.forEach { label ->
                        FilterChip(
                            selected = cycleLabel == label,
                            onClick = { cycleLabel = label },
                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                            shape = CircleShape,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = extras.surfacePure,
                                selectedContainerColor = extras.navSurface,
                                selectedLabelColor = extras.surfacePure,
                            ),
                        )
                    }
                }

                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it.take(120) },
                    label = { Text(stringResource(R.string.income_source_label)) },
                    placeholder = { Text(stringResource(R.string.income_source_placeholder)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = textFieldColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("income_source_input"),
                )
            }
        }

        if (validationError != null) {
            Text(
                text = validationError ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        Button(
            onClick = {
                val finalAmount = amountText.replace(",", ".").toDoubleOrNull()
                when {
                    finalAmount == null || finalAmount <= 0.0 || finalAmount > 100_000_000.0 -> {
                        validationError = amountInvalidErr
                    }
                    cycleLabel.isBlank() -> {
                        validationError = cycleRequiredErr
                    }
                    else -> {
                        validationError = null
                        val startLabel = if (period == CyclePeriod.MONTHLY) {
                            "١ ${cycleLabel.trim()}"
                        } else {
                            FawateeriFormatters.currentWeekStartArabic()
                        }
                        onSaveIncome(
                            finalAmount,
                            period,
                            cycleLabel.trim(),
                            startLabel,
                            source.trim().ifBlank { null },
                        )
                    }
                }
            },
            enabled = !isSaving,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = extras.surfacePure,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .testTag("save_income_button"),
        ) {
            if (isSaving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    color = extras.surfacePure,
                    strokeWidth = 2.dp,
                )
            } else {
                Text(
                    text = stringResource(R.string.income_save),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }

        // Recorded Incomes List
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
                                    text = record.source?.takeIf { it.isNotBlank() } ?: record.cycleStartLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                LtrCurrencyValue(
                                    symbol = "₺",
                                    value = FawateeriFormatters.formatWholeAmount(record.amount),
                                    symbolStyle = MaterialTheme.typography.labelMedium,
                                    symbolColor = extras.charcoal,
                                    valueStyle = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                                    valueColor = MaterialTheme.colorScheme.onSurface,
                                )
                                IconButton(
                                    onClick = { onDeleteIncome(record.id) },
                                    modifier = Modifier.testTag("delete_income_${record.id}"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.editor_delete),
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
}
