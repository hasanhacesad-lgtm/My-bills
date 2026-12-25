package com.example.ui.screens

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.FawateeriFormatters
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceLineItem
import com.example.ui.components.CircularHeaderIconButton
import com.example.ui.components.LtrCurrencyValue
import com.example.ui.components.categoryIcon
import com.example.ui.components.categoryLabel
import com.example.ui.theme.FawateeriThemeExtras

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InvoiceEditorScreen(
    editingInvoice: Invoice?,
    isSaving: Boolean,
    onBack: () -> Unit,
    onSave: (
        editingId: String?,
        title: String,
        amount: Double,
        categories: List<InvoiceCategory>,
        hasReceiptPhoto: Boolean,
        receiptPhotoUri: String?,
        notes: String?,
        lineItems: List<InvoiceLineItem>,
        invoiceDateMs: Long,
    ) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val extras = FawateeriThemeExtras.colors

    var title by rememberSaveable(editingInvoice?.id) {
        mutableStateOf(editingInvoice?.title ?: "")
    }
    var amountText by rememberSaveable(editingInvoice?.id) {
        mutableStateOf(
            editingInvoice?.let { FawateeriFormatters.formatDecimalAmount(it.amount).replace(",", "") } ?: ""
        )
    }
    var notes by rememberSaveable(editingInvoice?.id) {
        mutableStateOf(editingInvoice?.notes ?: "")
    }
    val selectedCategories = remember(editingInvoice?.id) {
        mutableStateListOf<InvoiceCategory>().apply {
            val initial = editingInvoice?.parsedCategories() ?: listOf(InvoiceCategory.GROCERIES)
            addAll(initial)
        }
    }
    val lineItems = remember(editingInvoice?.id) {
        mutableStateListOf<InvoiceLineItem>().apply {
            editingInvoice?.lineItems?.let { addAll(it) }
        }
    }
    var itemsExpanded by rememberSaveable(editingInvoice?.id) {
        mutableStateOf((editingInvoice?.lineItems?.isNotEmpty()) == true)
    }
    var newItemName by rememberSaveable { mutableStateOf("") }
    var newItemPrice by rememberSaveable { mutableStateOf("") }
    var newItemCategory by remember { mutableStateOf(InvoiceCategory.GROCERIES) }

    var receiptPhotoUri by rememberSaveable(editingInvoice?.id) {
        mutableStateOf(editingInvoice?.receiptPhotoUri)
    }
    var hasReceiptPhoto by rememberSaveable(editingInvoice?.id) {
        mutableStateOf(editingInvoice?.hasReceiptPhoto ?: false)
    }
    var validationError by remember { mutableStateOf<String?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // Zero-permission Android Photo Picker (Play Policy compliant)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Temporary read grant is still valid for current session
            }
            receiptPhotoUri = uri.toString()
            hasReceiptPhoto = true
        }
    }

    val titleRequiredErr = stringResource(R.string.validation_title_required)
    val amountInvalidErr = stringResource(R.string.validation_amount_invalid)
    val categoryRequiredErr = stringResource(R.string.validation_category_required)

    val parsedAmount = amountText.replace(",", ".").toDoubleOrNull() ?: 0.0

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
        // Top Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularHeaderIconButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(R.string.back_cd),
                    onClick = onBack,
                    testTag = "editor_back_button",
                )
                Text(
                    text = stringResource(
                        if (editingInvoice == null) R.string.editor_new_title else R.string.editor_edit_title
                    ),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (editingInvoice != null) {
                CircularHeaderIconButton(
                    icon = Icons.Rounded.DeleteOutline,
                    contentDescription = stringResource(R.string.editor_delete),
                    onClick = { showDeleteDialog = true },
                    testTag = "editor_delete_button",
                )
            }
        }

        // Obsidian Live Preview Card
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.navSurface,
            shadowElevation = 8.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = if (selectedCategories.size > 1) {
                            stringResource(R.string.cat_mixed)
                        } else {
                            selectedCategories.firstOrNull()?.let { categoryLabel(it) } ?: ""
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                    )
                    Text(
                        text = title.ifBlank { stringResource(R.string.editor_title_placeholder) },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (title.isBlank()) extras.muted else extras.surfacePure,
                        maxLines = 1,
                    )
                }
                LtrCurrencyValue(
                    symbol = "₺",
                    value = FawateeriFormatters.formatDecimalAmount(parsedAmount),
                    symbolStyle = MaterialTheme.typography.labelLarge,
                    symbolColor = extras.muted,
                    valueStyle = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                    valueColor = extras.surfacePure,
                )
            }
        }

        // Core Fields Card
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
                    value = title,
                    onValueChange = {
                        title = it.take(150)
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.editor_title_label)) },
                    placeholder = { Text(stringResource(R.string.editor_title_placeholder)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = textFieldColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("invoice_title_input"),
                )

                OutlinedTextField(
                    value = amountText,
                    onValueChange = { raw ->
                        val cleaned = raw.filter { it.isDigit() || it == '.' || it == ',' }
                        amountText = cleaned.take(12)
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.editor_amount_label)) },
                    placeholder = { Text(stringResource(R.string.editor_amount_placeholder)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(16.dp),
                    colors = textFieldColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("invoice_amount_input"),
                )

                // Multi-Select Categories
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.editor_categories_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        InvoiceCategory.entries.forEach { category ->
                            val isSelected = selectedCategories.contains(category)
                            FilterChip(
                                selected = isSelected,
                                onClick = {
                                    validationError = null
                                    if (isSelected) {
                                        if (selectedCategories.size > 1) {
                                            selectedCategories.remove(category)
                                        }
                                    } else {
                                        selectedCategories.add(category)
                                    }
                                },
                                label = { Text(categoryLabel(category)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = categoryIcon(category),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                shape = CircleShape,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = extras.surfacePure,
                                    labelColor = MaterialTheme.colorScheme.onSurface,
                                    iconColor = extras.charcoal,
                                    selectedContainerColor = extras.navSurface,
                                    selectedLabelColor = extras.surfacePure,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.primary,
                                ),
                                modifier = Modifier.testTag("category_chip_${category.wireValue}"),
                            )
                        }
                    }
                }
            }
        }

        // Collapsible / Expandable Line Items Breakdown (matches Stitch InvoiceEditorCollapsed -> Expanded)
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.surfaceElevated,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(18.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { itemsExpanded = !itemsExpanded }
                        .padding(vertical = 4.dp)
                        .testTag("toggle_line_items_button"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${stringResource(R.string.editor_line_items_toggle)} (${lineItems.size})",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Icon(
                        imageVector = if (itemsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                AnimatedVisibility(visible = itemsExpanded) {
                    Column(
                        modifier = Modifier.padding(top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        lineItems.forEachIndexed { index, item ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = extras.surfacePure,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = categoryIcon(InvoiceCategory.fromWire(item.category)),
                                            contentDescription = null,
                                            tint = extras.charcoal,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = item.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        LtrCurrencyValue(
                                            symbol = "₺",
                                            value = FawateeriFormatters.formatDecimalAmount(item.price),
                                            symbolStyle = MaterialTheme.typography.bodySmall,
                                            symbolColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            valueStyle = MaterialTheme.typography.titleMedium,
                                            valueColor = MaterialTheme.colorScheme.onSurface,
                                        )
                                        IconButton(
                                            onClick = {
                                                lineItems.removeAt(index)
                                                if (lineItems.isNotEmpty()) {
                                                    amountText = FawateeriFormatters
                                                        .formatDecimalAmount(lineItems.sumOf { it.price })
                                                        .replace(",", "")
                                                }
                                            },
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Close,
                                                contentDescription = stringResource(R.string.editor_delete),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Add new item row
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = newItemName,
                                onValueChange = { newItemName = it.take(60) },
                                placeholder = { Text(stringResource(R.string.editor_item_name_placeholder)) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                colors = textFieldColors,
                                modifier = Modifier.weight(1.4f),
                            )
                            OutlinedTextField(
                                value = newItemPrice,
                                onValueChange = { raw ->
                                    newItemPrice = raw.filter { it.isDigit() || it == '.' || it == ',' }.take(8)
                                },
                                placeholder = { Text(stringResource(R.string.editor_item_price_placeholder)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                shape = RoundedCornerShape(14.dp),
                                colors = textFieldColors,
                                modifier = Modifier.weight(0.9f),
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            InvoiceCategory.entries.forEach { cat ->
                                FilterChip(
                                    selected = newItemCategory == cat,
                                    onClick = { newItemCategory = cat },
                                    label = { Text(categoryLabel(cat), style = MaterialTheme.typography.labelSmall) },
                                    shape = CircleShape,
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = extras.surfacePure,
                                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                                        selectedLabelColor = extras.surfacePure,
                                    ),
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                val priceVal = newItemPrice.replace(",", ".").toDoubleOrNull()
                                if (newItemName.isNotBlank() && priceVal != null && priceVal > 0.0) {
                                    lineItems.add(
                                        InvoiceLineItem(
                                            name = newItemName.trim(),
                                            price = priceVal,
                                            category = newItemCategory.wireValue,
                                        )
                                    )
                                    // Sync title, total amount, and categories from items
                                    title = lineItems.joinToString("، ") { it.name }.take(150)
                                    amountText = FawateeriFormatters
                                        .formatDecimalAmount(lineItems.sumOf { it.price })
                                        .replace(",", "")
                                    if (!selectedCategories.contains(newItemCategory)) {
                                        selectedCategories.add(newItemCategory)
                                    }
                                    newItemName = ""
                                    newItemPrice = ""
                                }
                            },
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("add_line_item_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(stringResource(R.string.editor_add_item))
                        }
                    }
                }
            }
        }

        // Receipt Photo Picker + Notes
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = extras.surfaceElevated,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!receiptPhotoUri.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(170.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(extras.surfaceSubtle),
                    ) {
                        AsyncImage(
                            model = receiptPhotoUri,
                            contentDescription = stringResource(R.string.receipt_photo_attached_cd),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("attach_receipt_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PhotoCamera,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(
                            text = stringResource(
                                if (hasReceiptPhoto) R.string.editor_change_receipt else R.string.editor_attach_receipt
                            ),
                            maxLines = 1,
                        )
                    }

                    if (hasReceiptPhoto) {
                        TextButton(
                            onClick = {
                                receiptPhotoUri = null
                                hasReceiptPhoto = false
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("remove_receipt_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.editor_remove_receipt),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it.take(500) },
                    label = { Text(stringResource(R.string.editor_notes_label)) },
                    placeholder = { Text(stringResource(R.string.editor_notes_placeholder)) },
                    minLines = 2,
                    maxLines = 4,
                    shape = RoundedCornerShape(16.dp),
                    colors = textFieldColors,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("invoice_notes_input"),
                )
            }
        }

        if (validationError != null) {
            Text(
                text = validationError ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        Button(
            onClick = {
                val finalAmount = amountText.replace(",", ".").toDoubleOrNull()
                when {
                    title.isBlank() -> validationError = titleRequiredErr
                    finalAmount == null || finalAmount <= 0.0 || finalAmount > 100_000_000.0 -> {
                        validationError = amountInvalidErr
                    }
                    selectedCategories.isEmpty() -> validationError = categoryRequiredErr
                    else -> {
                        validationError = null
                        onSave(
                            editingInvoice?.id,
                            title.trim(),
                            finalAmount,
                            selectedCategories.toList(),
                            hasReceiptPhoto,
                            receiptPhotoUri,
                            notes.trim().ifBlank { null },
                            lineItems.toList(),
                            editingInvoice?.invoiceDateMs ?: System.currentTimeMillis(),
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
                .testTag("save_invoice_button"),
        ) {
            if (isSaving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    color = extras.surfacePure,
                    strokeWidth = 2.dp,
                )
            } else {
                Text(
                    text = stringResource(R.string.editor_save),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    if (showDeleteDialog && editingInvoice != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = extras.surfacePure,
            title = { Text(stringResource(R.string.editor_delete)) },
            text = { Text("هل أنت متأكد من حذف فاتورة \"${editingInvoice.title}\"؟") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        onDelete(editingInvoice.id)
                    },
                ) {
                    Text(
                        text = stringResource(R.string.editor_delete),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text("إلغاء")
                }
            },
        )
    }
}
