package com.example.ui.screens

import android.net.Uri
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.data.CustomCurrencyResult
import com.example.data.DraftCategoryAnalysis
import com.example.data.DraftLineItem
import com.example.data.DraftValidationResult
import com.example.data.FawateeriFormatters
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.data.InvoiceCurrencyCode
import com.example.data.InvoiceDraftLogic
import com.example.data.InvoiceEditBase
import com.example.data.ReceiptAttachmentStore
import com.example.data.ValidatedInvoiceSnapshot
import com.example.ui.InvoiceEditorDraftState
import com.example.ui.components.CircularHeaderIconButton
import com.example.ui.components.LtrCurrencyValue
import com.example.ui.components.StitchIcons
import com.example.ui.components.categoryAccentColor
import com.example.ui.components.categoryIcon
import com.example.ui.components.categoryLabel
import com.example.ui.theme.FawateeriThemeExtras
import com.example.ui.theme.currencyGlyphTextStyle
import kotlin.math.roundToInt

private val DraftRowsSaver = listSaver<SnapshotStateList<DraftLineItem>, Any>(
    save = { list ->
        list.flatMap { row ->
            listOf(
                row.id,
                row.name,
                row.quantityText,
                row.unitPriceText,
                row.category?.wireValue ?: "",
            )
        }
    },
    restore = { flat ->
        val restored = mutableStateListOf<DraftLineItem>()
        var i = 0
        while (i + 4 < flat.size) {
            val id = (flat[i] as? Number)?.toLong() ?: (i / 5 + 1L)
            val name = flat[i + 1] as? String ?: ""
            val qty = flat[i + 2] as? String ?: "1"
            val price = flat[i + 3] as? String ?: ""
            val catRaw = flat[i + 4] as? String ?: ""
            val cat = if (catRaw.isEmpty()) null else InvoiceCategory.fromWire(catRaw)
            restored.add(
                DraftLineItem(
                    id = id,
                    name = name,
                    quantityText = qty,
                    unitPriceText = price,
                    category = cat,
                )
            )
            i += 5
        }
        if (restored.isEmpty()) {
            restored.add(DraftLineItem(id = 1L))
        }
        restored
    },
)

@Composable
fun InvoiceEditorScreen(
    editingInvoice: Invoice?,
    isSaving: Boolean,
    onBack: () -> Unit,
    onSave: (editingId: String?, snapshot: ValidatedInvoiceSnapshot) -> Unit,
    onDelete: (String) -> Unit,
    modifier: Modifier = Modifier,
    capturedEditBase: InvoiceEditBase? = null,
    editorSessionKey: String? = null,
    externalDraft: InvoiceEditorDraftState? = null,
    onDraftChanged: (((InvoiceEditorDraftState) -> InvoiceEditorDraftState) -> Unit)? = null,
    currentUid: String? = null,
    currentTimeMsProvider: () -> Long = { System.currentTimeMillis() },
    onStageReceiptPhoto: ((Uri) -> Result<String>)? = null,
    onDiscardStagedReceipt: ((String) -> Unit)? = null,
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val extras = FawateeriThemeExtras.colors
    val useExternalDraft = externalDraft != null && onDraftChanged != null

    // Latch initial opened invoice and edit provenance once per editor session so background
    // stream updates or remote deletion never discard dirty edits or flip Edit into Create.
    val latchedSessionInvoice = remember(editorSessionKey, externalDraft?.editorRouteId) {
        externalDraft?.initialInvoice ?: editingInvoice
    }
    val latchedEditBase = remember(editorSessionKey, externalDraft?.editorRouteId) {
        externalDraft?.editBase ?: capturedEditBase ?: latchedSessionInvoice?.toEditBase()
    }
    val latchedInvoiceId = externalDraft?.editingInvoiceId ?: latchedEditBase?.invoiceId ?: latchedSessionInvoice?.id
    val isEditingExisting = latchedInvoiceId != null
    val editorKey = externalDraft?.editorRouteId ?: editorSessionKey ?: latchedInvoiceId ?: "new_invoice"
    val initialDraft = remember(editorKey) {
        InvoiceDraftLogic.draftFromInvoice(latchedSessionInvoice)
    }

    val localRows = rememberSaveable(editorKey, saver = DraftRowsSaver) {
        mutableStateListOf<DraftLineItem>().apply { addAll(initialDraft.rows) }
    }
    var localNextRowId by rememberSaveable(editorKey) {
        mutableLongStateOf(initialDraft.nextRowId)
    }
    var localCurrencyCodeName by rememberSaveable(editorKey) {
        mutableStateOf(initialDraft.currencyCode.wireValue)
    }
    var localCustomCurrencyLabel by rememberSaveable(editorKey) {
        mutableStateOf(initialDraft.customCurrencyLabel)
    }
    var localAnalysisExpanded by rememberSaveable(editorKey) { mutableStateOf(false) }
    var localNotes by rememberSaveable(editorKey) { mutableStateOf(latchedSessionInvoice?.notes ?: "") }
    var localReceiptPhotoUri by rememberSaveable(editorKey) { mutableStateOf(latchedSessionInvoice?.receiptPhotoUri) }
    var localHasReceiptPhoto by rememberSaveable(editorKey) { mutableStateOf(latchedSessionInvoice?.hasReceiptPhoto ?: false) }
    var localStagedReceiptRef by rememberSaveable(editorKey) { mutableStateOf<String?>(null) }
    val localCommittedReceiptRef = remember(editorKey) {
        if (latchedSessionInvoice?.hasReceiptPhoto == true) {
            latchedSessionInvoice.receiptPhotoUri?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
    }
    val localInvoiceDateMs = rememberSaveable(editorKey) {
        latchedEditBase?.originalInvoiceDateMs?.takeIf { it > 0L }
            ?: latchedSessionInvoice?.invoiceDateMs?.takeIf { it > 0L }
            ?: currentTimeMsProvider()
    }
    var localLegacyAck by rememberSaveable(editorKey) {
        mutableStateOf(!initialDraft.legacyReconciliationRequired)
    }

    val rows: List<DraftLineItem> = if (useExternalDraft) externalDraft!!.rows else localRows
    val activeCurrencyCode = if (useExternalDraft) {
        externalDraft!!.currencyCode
    } else {
        InvoiceCurrencyCode.fromWire(localCurrencyCodeName)
    }
    val customCurrencyLabel = if (useExternalDraft) externalDraft!!.customCurrencyLabel else localCustomCurrencyLabel
    val analysisExpanded = if (useExternalDraft) externalDraft!!.analysisExpanded else localAnalysisExpanded
    val notes = if (useExternalDraft) externalDraft!!.notes else localNotes
    val receiptPhotoUri = if (useExternalDraft) externalDraft!!.receiptPhotoUri else localReceiptPhotoUri
    val hasReceiptPhoto = if (useExternalDraft) externalDraft!!.hasReceiptPhoto else localHasReceiptPhoto
    val stagedReceiptRef = if (useExternalDraft) externalDraft!!.stagedReceiptRef else localStagedReceiptRef
    val committedReceiptRef = if (useExternalDraft) externalDraft!!.committedReceiptRef else localCommittedReceiptRef
    val invoiceDateMs = if (useExternalDraft) externalDraft!!.invoiceDateMs else localInvoiceDateMs
    val legacyReconciliationRequired = if (useExternalDraft) {
        externalDraft!!.legacyReconciliationRequired
    } else {
        initialDraft.legacyReconciliationRequired
    }
    val legacyReasonMessage = if (useExternalDraft) {
        externalDraft!!.legacyReasonMessage
    } else {
        initialDraft.legacyReasonMessage
    }
    val legacyReconciliationAcknowledged = if (useExternalDraft) {
        externalDraft!!.legacyReconciliationAcknowledged
    } else {
        localLegacyAck
    }

    var currencyMenuExpanded by remember { mutableStateOf(false) }
    var editingCustomCurrency by remember { mutableStateOf(false) }
    var customCurrencyInput by remember(customCurrencyLabel) { mutableStateOf(customCurrencyLabel) }

    var validationError by remember { mutableStateOf<String?>(null) }
    var errorRowId by remember { mutableStateOf<Long?>(null) }
    var pendingFocusRowId by remember { mutableStateOf<Long?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isStagingReceipt by remember { mutableStateOf(false) }

    val stagingScope = rememberCoroutineScope()
    val editorActiveFlag = remember(editorKey) { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(editorKey) {
        onDispose { editorActiveFlag.set(false) }
    }

    val activeCurrencySymbol = InvoiceDraftLogic.resolveCurrencySymbol(
        currencyCode = activeCurrencyCode,
        customCurrencyLabel = customCurrencyLabel,
    )

    val liveSummary = InvoiceDraftLogic.calculateLiveSummary(rows)
    val displayProductCount = rows.size

    fun discardIfUnreferenced(ref: String?) {
        if (ref.isNullOrBlank() || ref == committedReceiptRef) return
        if (onDiscardStagedReceipt != null) {
            onDiscardStagedReceipt(ref)
        } else {
            ReceiptAttachmentStore.deleteLocalReceiptIfOwned(context.filesDir, currentUid, ref)
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null && !isSaving && !isStagingReceipt) {
            isStagingReceipt = true
            val capturedRouteKey = editorKey
            val capturedUid = currentUid
            val prevStagedSnapshot = stagedReceiptRef
            stagingScope.launch {
                val stageResult: Result<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    when {
                        onStageReceiptPhoto != null -> onStageReceiptPhoto(uri)
                        !capturedUid.isNullOrBlank() -> ReceiptAttachmentStore.stagePickedImage(context, capturedUid, uri)
                        else -> Result.failure(IllegalStateException("تعذر حفظ الصورة محلياً بدون مساحة عمل نشطة"))
                    }
                }
                isStagingReceipt = false
                if (!editorActiveFlag.get() || capturedRouteKey != editorKey) {
                    // Route disposed or switched while staging was running; safely discard orphan staging file.
                    stageResult.getOrNull()?.let { lateRef -> discardIfUnreferenced(lateRef) }
                    return@launch
                }
                stageResult.onSuccess { newOpaqueRef ->
                    if (prevStagedSnapshot != null && prevStagedSnapshot != newOpaqueRef) {
                        discardIfUnreferenced(prevStagedSnapshot)
                    }
                    if (useExternalDraft) {
                        onDraftChanged!! {
                            it.copy(
                                receiptPhotoUri = newOpaqueRef,
                                hasReceiptPhoto = true,
                                stagedReceiptRef = newOpaqueRef,
                            )
                        }
                    } else {
                        localReceiptPhotoUri = newOpaqueRef
                        localHasReceiptPhoto = true
                        localStagedReceiptRef = newOpaqueRef
                    }
                    validationError = null
                }.onFailure { err ->
                    validationError = err.message ?: "تعذر حفظ صورة الفاتورة محلياً"
                }
            }
        }
    }

    val resolvedReceipt = remember(hasReceiptPhoto, receiptPhotoUri, currentUid) {
        if (hasReceiptPhoto && !receiptPhotoUri.isNullOrBlank()) {
            ReceiptAttachmentStore.resolveForDisplay(
                context = context,
                currentUid = currentUid,
                rawRef = receiptPhotoUri,
            )
        } else {
            null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding()
            .navigationBarsPadding(),
    ) {
        // Scrollable Flat Borderless Canvas matching Stitch invoice-editor-collapsed & expanded-analysis
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            // Top Header: Circular White Back Button + Title/Subtitle (Right) & Compact Circular Currency Selector (Left)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    CircularHeaderIconButton(
                        icon = StitchIcons.ArrowForward,
                        contentDescription = stringResource(R.string.back_cd),
                        onClick = onBack,
                        testTag = "editor_back_button",
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(
                                if (!isEditingExisting) R.string.editor_new_title else R.string.editor_edit_title
                            ),
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.editor_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Compact Circular Currency Switcher
                val currencyToggleCd = "${stringResource(R.string.editor_currency_cd)}: $activeCurrencySymbol"
                Box {
                    IconButton(
                        onClick = {
                            if (isSaving) return@IconButton
                            validationError = null
                            if (editingCustomCurrency) {
                                editingCustomCurrency = false
                                currencyMenuExpanded = false
                            } else {
                                currencyMenuExpanded = !currencyMenuExpanded
                            }
                        },
                        enabled = !isSaving,
                        modifier = Modifier
                            .semantics { contentDescription = currencyToggleCd }
                            .testTag("currency_toggle_button"),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (currencyMenuExpanded || editingCustomCurrency) {
                                extras.navSurface
                            } else {
                                extras.surfacePure
                            },
                            shadowElevation = 2.dp,
                            modifier = Modifier.size(44.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = activeCurrencySymbol.take(4),
                                    style = currencyGlyphTextStyle(
                                        activeCurrencySymbol,
                                        MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    ),
                                    color = if (currencyMenuExpanded || editingCustomCurrency) {
                                        extras.surfacePure
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    DropdownMenu(
                        expanded = currencyMenuExpanded && !isSaving,
                        onDismissRequest = { currencyMenuExpanded = false },
                        containerColor = extras.surfacePure,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.testTag("currency_picker_menu"),
                    ) {
                        val remainingStandards = listOf(
                            InvoiceCurrencyCode.TRY,
                            InvoiceCurrencyCode.USD,
                            InvoiceCurrencyCode.EUR,
                        ).filter { it != activeCurrencyCode }

                        remainingStandards.forEach { code ->
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = code.defaultSymbol,
                                            style = currencyGlyphTextStyle(
                                                code.defaultSymbol,
                                                MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = code.wireValue,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = {
                                    if (useExternalDraft) {
                                        onDraftChanged!! { it.copy(currencyCode = code) }
                                    } else {
                                        localCurrencyCodeName = code.wireValue
                                    }
                                    currencyMenuExpanded = false
                                    editingCustomCurrency = false
                                    validationError = null
                                },
                                modifier = Modifier.testTag("currency_option_${code.wireValue}"),
                            )
                        }

                        DropdownMenuItem(
                            text = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = StitchIcons.Edit,
                                        contentDescription = stringResource(R.string.editor_custom_currency_cd),
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.editor_custom_currency_cd),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            },
                            onClick = {
                                currencyMenuExpanded = false
                                customCurrencyInput = customCurrencyLabel
                                editingCustomCurrency = true
                            },
                            modifier = Modifier.testTag("currency_option_CUSTOM"),
                        )
                    }
                }
            }

            // Minimal Custom Currency Input Pill (only visible when custom currency is being entered)
            AnimatedVisibility(visible = editingCustomCurrency && !isSaving) {
                Surface(
                    shape = CircleShape,
                    color = extras.surfacePure,
                    shadowElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (customCurrencyInput.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.editor_custom_currency_placeholder),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = extras.muted,
                                )
                            }
                            BasicTextField(
                                value = customCurrencyInput,
                                onValueChange = { raw ->
                                    if (!isSaving && raw.length <= InvoiceDraftLogic.MAX_CUSTOM_CURRENCY_LENGTH) {
                                        customCurrencyInput = raw
                                        validationError = null
                                    }
                                },
                                enabled = !isSaving,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.titleMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("custom_currency_input"),
                            )
                        }
                        IconButton(
                            onClick = {
                                if (isSaving) return@IconButton
                                when (val res = InvoiceDraftLogic.validateCustomCurrencyLabel(customCurrencyInput)) {
                                    is CustomCurrencyResult.Valid -> {
                                        if (useExternalDraft) {
                                            onDraftChanged!! {
                                                it.copy(
                                                    customCurrencyLabel = res.label,
                                                    currencyCode = InvoiceCurrencyCode.CUSTOM,
                                                )
                                            }
                                        } else {
                                            localCustomCurrencyLabel = res.label
                                            localCurrencyCodeName = InvoiceCurrencyCode.CUSTOM.wireValue
                                        }
                                        editingCustomCurrency = false
                                        validationError = null
                                    }
                                    is CustomCurrencyResult.Invalid -> {
                                        validationError = res.message
                                    }
                                }
                            },
                            enabled = !isSaving,
                            modifier = Modifier.testTag("custom_currency_confirm"),
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = extras.navSurface,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = StitchIcons.Check,
                                        contentDescription = stringResource(R.string.editor_confirm_cd),
                                        tint = extras.surfacePure,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                        IconButton(
                            onClick = {
                                editingCustomCurrency = false
                                customCurrencyInput = customCurrencyLabel
                                validationError = null
                            },
                            enabled = !isSaving,
                            modifier = Modifier.testTag("custom_currency_cancel"),
                        ) {
                            Icon(
                                imageVector = StitchIcons.Close,
                                contentDescription = stringResource(R.string.editor_cancel_cd),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            // Legacy Unreconciled Record Notice (only when editing legacy mixed/inconsistent invoice)
            if (legacyReconciliationRequired && !legacyReconciliationAcknowledged) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(extras.surfaceElevated)
                        .padding(14.dp)
                        .testTag("legacy_reconciliation_banner"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = legacyReasonMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (liveSummary.totalMinor > 0L) {
                        TextButton(
                            onClick = {
                                if (isSaving) return@TextButton
                                if (useExternalDraft) {
                                    onDraftChanged!! { it.copy(legacyReconciliationAcknowledged = true) }
                                } else {
                                    localLegacyAck = true
                                }
                                validationError = null
                            },
                            enabled = !isSaving,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("legacy_reconcile_confirm_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.editor_legacy_reconcile_confirm),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            // Products Section (flat borderless rows on continuous #E9E9E7 canvas)
            Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.editor_products_header),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = FawateeriFormatters.formatArabicProductCount(displayProductCount),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = extras.muted,
                        modifier = Modifier.testTag("editor_product_count"),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    rows.forEachIndexed { index, row ->
                        androidx.compose.runtime.key(row.id) {
                            EditableProductRow(
                                index = index,
                                row = row,
                                currencySymbol = activeCurrencySymbol,
                                canRemove = rows.size > 1,
                                enabled = !isSaving,
                                hasError = errorRowId == row.id,
                                shouldRequestFocus = pendingFocusRowId == row.id,
                                onFocusConsumed = {
                                    if (pendingFocusRowId == row.id) {
                                        pendingFocusRowId = null
                                    }
                                },
                                onUpdate = { updated ->
                                    if (isSaving) return@EditableProductRow
                                    if (useExternalDraft) {
                                        onDraftChanged!! { state ->
                                            val updatedList = state.rows.map { existing ->
                                                if (existing.id == row.id) updated else existing
                                            }
                                            state.withRows(updatedList)
                                        }
                                    } else {
                                        val pos = localRows.indexOfFirst { it.id == row.id }
                                        if (pos >= 0) {
                                            localRows[pos] = updated
                                        }
                                    }
                                    validationError = null
                                    errorRowId = null
                                },
                                onRemove = {
                                    if (isSaving) return@EditableProductRow
                                    if (useExternalDraft) {
                                        onDraftChanged!! { state ->
                                            if (state.rows.size > 1) {
                                                state.withRows(state.rows.filterNot { it.id == row.id })
                                            } else {
                                                state
                                            }
                                        }
                                    } else {
                                        val pos = localRows.indexOfFirst { it.id == row.id }
                                        if (pos >= 0 && localRows.size > 1) {
                                            localRows.removeAt(pos)
                                        }
                                    }
                                    validationError = null
                                    errorRowId = null
                                },
                            )
                        }
                    }
                }

                // Add Product Action ("+ إضافة منتج") — immediately appends an empty editable row
                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(CircleShape)
                        .clickable(enabled = !isSaving, role = Role.Button) {
                            if (rows.size >= InvoiceDraftLogic.MAX_LINE_ITEMS) {
                                validationError = "الحد الأقصى هو ٣٠ منتجاً في الفاتورة الواحدة"
                                errorRowId = null
                            } else {
                                if (useExternalDraft) {
                                    val createdId = externalDraft!!.nextRowId
                                    onDraftChanged!! { state ->
                                        if (state.rows.size >= InvoiceDraftLogic.MAX_LINE_ITEMS) {
                                            state
                                        } else {
                                            val nextId = state.nextRowId
                                            state.withRows(
                                                newRows = state.rows + DraftLineItem(id = nextId),
                                                newNextRowId = nextId + 1L,
                                            )
                                        }
                                    }
                                    pendingFocusRowId = createdId
                                } else {
                                    val createdId = localNextRowId++
                                    localRows.add(DraftLineItem(id = createdId))
                                    pendingFocusRowId = createdId
                                }
                                validationError = null
                                errorRowId = null
                            }
                        }
                        .padding(vertical = 8.dp, horizontal = 4.dp)
                        .testTag("add_product_row_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = StitchIcons.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.editor_add_item),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            // Flat Optional Receipt Photo Attachment Row (local-only on this device; A07)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = !isSaving && !isStagingReceipt, role = Role.Button) {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        }
                        .padding(vertical = 6.dp)
                        .testTag("attach_receipt_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = StitchIcons.AddAPhoto,
                            contentDescription = null,
                            tint = extras.charcoal,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(
                                    when {
                                        isStagingReceipt -> R.string.editor_staging_receipt
                                        hasReceiptPhoto -> R.string.editor_change_receipt
                                        else -> R.string.editor_attach_receipt
                                    }
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.editor_attach_receipt_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("receipt_local_only_subtitle"),
                            )
                        }
                    }

                    if (hasReceiptPhoto && !isStagingReceipt) {
                        TextButton(
                            onClick = {
                                if (isSaving) return@TextButton
                                discardIfUnreferenced(stagedReceiptRef)
                                if (useExternalDraft) {
                                    onDraftChanged!! {
                                        it.copy(
                                            receiptPhotoUri = null,
                                            hasReceiptPhoto = false,
                                            stagedReceiptRef = null,
                                        )
                                    }
                                } else {
                                    localReceiptPhotoUri = null
                                    localHasReceiptPhoto = false
                                    localStagedReceiptRef = null
                                }
                            },
                            enabled = !isSaving,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("remove_receipt_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.editor_remove_receipt),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                when (resolvedReceipt) {
                    is ReceiptAttachmentStore.ResolvedReceiptAttachment.LocalFile -> {
                        val imageRequest = remember(resolvedReceipt.file.absolutePath) {
                            ImageRequest.Builder(context)
                                .data(resolvedReceipt.file)
                                .size(ReceiptAttachmentStore.PREVIEW_MAX_SIZE_PX)
                                .build()
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(150.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(extras.surfaceSubtle)
                                .testTag("receipt_preview_image"),
                        ) {
                            AsyncImage(
                                model = imageRequest,
                                contentDescription = stringResource(R.string.receipt_photo_attached_cd),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    is ReceiptAttachmentStore.ResolvedReceiptAttachment.LegacyContentUri -> {
                        val imageRequest = remember(resolvedReceipt.rawUri) {
                            ImageRequest.Builder(context)
                                .data(resolvedReceipt.uri)
                                .size(ReceiptAttachmentStore.PREVIEW_MAX_SIZE_PX)
                                .build()
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(150.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(extras.surfaceSubtle)
                                .testTag("receipt_preview_image"),
                        ) {
                            AsyncImage(
                                model = imageRequest,
                                contentDescription = stringResource(R.string.receipt_photo_attached_cd),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    is ReceiptAttachmentStore.ResolvedReceiptAttachment.Unavailable -> {
                        val noticeRes = when (resolvedReceipt.reason) {
                            ReceiptAttachmentStore.ReceiptUnavailableReason.MISSING_ON_THIS_DEVICE,
                            ReceiptAttachmentStore.ReceiptUnavailableReason.DIFFERENT_ACCOUNT ->
                                R.string.editor_receipt_unavailable_local
                            ReceiptAttachmentStore.ReceiptUnavailableReason.LEGACY_PERMISSION_REVOKED ->
                                R.string.editor_receipt_unavailable_legacy
                            ReceiptAttachmentStore.ReceiptUnavailableReason.UNSAFE_OR_INVALID_URI ->
                                R.string.editor_receipt_unavailable_invalid
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = extras.surfaceElevated,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("receipt_unavailable_notice"),
                        ) {
                            Text(
                                text = stringResource(noticeRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                    }
                    null -> Unit
                }
            }

            // Automatic Calculated Total + "المزيد" / "إخفاء" Toggle Pill
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.editor_total_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LtrCurrencyValue(
                            symbol = activeCurrencySymbol,
                            value = FawateeriFormatters.formatMinorAmount(liveSummary.totalMinor),
                            symbolStyle = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                            symbolColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            valueStyle = MaterialTheme.typography.displayMedium.copy(fontFeatureSettings = "tnum"),
                            valueColor = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.testTag("editor_total_amount"),
                        )
                    }

                    Surface(
                        onClick = {
                            if (useExternalDraft) {
                                onDraftChanged!! { it.copy(analysisExpanded = !it.analysisExpanded) }
                            } else {
                                localAnalysisExpanded = !localAnalysisExpanded
                            }
                        },
                        shape = CircleShape,
                        color = extras.surfaceSubtle,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("toggle_analysis_button"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    if (analysisExpanded) R.string.editor_hide else R.string.editor_more
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Icon(
                                imageVector = if (analysisExpanded) StitchIcons.ExpandLess else StitchIcons.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                // Inline Category Analysis (ONLY revealed when "المزيد" is toggled open)
                AnimatedVisibility(visible = analysisExpanded) {
                    InlineCategoryAnalysis(
                        breakdown = liveSummary.categoryBreakdown,
                        currencySymbol = activeCurrencySymbol,
                        modifier = Modifier.testTag("editor_inline_analysis"),
                    )
                }
            }

            // Preserve existing notes when editing an invoice that has notes (flat borderless line)
            if (isEditingExisting && (!latchedSessionInvoice?.notes.isNullOrBlank() || notes.isNotBlank())) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.editor_notes_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    BasicTextField(
                        value = notes,
                        onValueChange = { next ->
                            if (isSaving) return@BasicTextField
                            val bounded = next.take(500)
                            if (useExternalDraft) {
                                onDraftChanged!! { it.copy(notes = bounded) }
                            } else {
                                localNotes = bounded
                            }
                        },
                        enabled = !isSaving,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("invoice_notes_input"),
                    )
                }
            }

            // Read-Only Automatic Purchase Date Row at Bottom
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.editor_purchase_date),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = FawateeriFormatters.formatArabicFullDate(invoiceDateMs),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("editor_purchase_date"),
                )
            }

            if (isEditingExisting) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    TextButton(
                        onClick = { if (!isSaving) showDeleteDialog = true },
                        enabled = !isSaving,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("editor_delete_button"),
                    ) {
                        Text(
                            text = stringResource(R.string.editor_delete),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }

        // Inline Validation Message + Sticky Bottom Obsidian Save CTA
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (validationError != null) {
                Text(
                    text = validationError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("editor_validation_error"),
                )
            }

            Button(
                onClick = {
                    if (isSaving) return@Button
                    val result = InvoiceDraftLogic.validateAndBuildSnapshot(
                        rows = rows.toList(),
                        currencyCode = activeCurrencyCode,
                        customCurrencyLabel = customCurrencyLabel,
                        hasReceiptPhoto = hasReceiptPhoto,
                        receiptPhotoUri = receiptPhotoUri,
                        notes = notes,
                        invoiceDateMs = invoiceDateMs,
                        legacyReconciliationRequired = legacyReconciliationRequired,
                        legacyReconciliationAcknowledged = legacyReconciliationAcknowledged,
                    )
                    when (result) {
                        is DraftValidationResult.Valid -> {
                            validationError = null
                            errorRowId = null
                            onSave(latchedInvoiceId, result.snapshot)
                        }
                        is DraftValidationResult.Invalid -> {
                            validationError = result.message
                            errorRowId = result.rowId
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
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }
        }
    }

    if (showDeleteDialog && latchedInvoiceId != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = extras.surfacePure,
            title = { Text(stringResource(R.string.editor_delete)) },
            text = { Text("هل أنت متأكد من حذف فاتورة \"${latchedSessionInvoice?.title.orEmpty()}\"؟") },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (isSaving) return@TextButton
                        showDeleteDialog = false
                        onDelete(latchedInvoiceId)
                    },
                    enabled = !isSaving,
                    modifier = Modifier.testTag("editor_confirm_delete_button"),
                ) {
                    Text(
                        text = stringResource(R.string.editor_delete),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.editor_cancel_cd))
                }
            },
        )
    }
}

@Composable
private fun EditableProductRow(
    index: Int,
    row: DraftLineItem,
    currencySymbol: String,
    canRemove: Boolean,
    enabled: Boolean,
    hasError: Boolean,
    shouldRequestFocus: Boolean,
    onFocusConsumed: () -> Unit,
    onUpdate: (DraftLineItem) -> Unit,
    onRemove: () -> Unit,
) {
    val extras = FawateeriThemeExtras.colors
    var categoryMenuExpanded by remember { mutableStateOf(false) }
    val nameFocusRequester = remember { FocusRequester() }

    LaunchedEffect(shouldRequestFocus) {
        if (shouldRequestFocus) {
            try {
                nameFocusRequester.requestFocus()
            } catch (_: IllegalStateException) {
                // Ignore if node detached
            }
            onFocusConsumed()
        }
    }

    val lineTotalMinor = InvoiceDraftLogic.lineTotalMinorForRow(row)
    val parsedQty = (InvoiceDraftLogic.parsePositiveQuantity(row.quantityText)
        as? com.example.data.QuantityParseResult.Valid)?.quantity ?: 1

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("product_row_$index"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Line 1 (RTL reading order): Product Name (flexible) | Quantity (compact) | Unit Price (compact LTR) | Remove
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Product Name (borderless, 48dp accessible touch height)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (row.name.isEmpty()) {
                    Text(
                        text = stringResource(R.string.editor_item_name_placeholder),
                        style = MaterialTheme.typography.titleMedium,
                        color = extras.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = row.name,
                    onValueChange = { next ->
                        if (enabled) {
                            onUpdate(row.copy(name = next.take(InvoiceDraftLogic.MAX_ITEM_NAME_LENGTH)))
                        }
                    },
                    enabled = enabled,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(nameFocusRequester)
                        .testTag("row_name_$index"),
                )
            }

            // Compact Quantity Input ("× 1")
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "×",
                        style = MaterialTheme.typography.bodySmall,
                        color = extras.muted,
                    )
                    Box(
                        modifier = Modifier
                            .width(40.dp)
                            .heightIn(min = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (row.quantityText.isEmpty()) {
                            Text(
                                text = stringResource(R.string.editor_item_qty_placeholder),
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontFeatureSettings = "tnum",
                                    textAlign = TextAlign.Center,
                                ),
                                color = extras.muted,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        BasicTextField(
                            value = row.quantityText,
                            onValueChange = { next ->
                                if (enabled) {
                                    onUpdate(row.copy(quantityText = next.take(6)))
                                }
                            },
                            enabled = enabled,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("row_qty_$index"),
                        )
                    }
                }
            }

            // Compact Unit Price Input (LTR: currency symbol + numeric input)
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = currencySymbol,
                        style = currencyGlyphTextStyle(
                            currencySymbol,
                            MaterialTheme.typography.labelMedium,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box(
                        modifier = Modifier
                            .widthIn(min = 56.dp, max = 82.dp)
                            .heightIn(min = 48.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        if (row.unitPriceText.isEmpty()) {
                            Text(
                                text = stringResource(R.string.editor_item_price_placeholder),
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                    textAlign = TextAlign.End,
                                ),
                                color = extras.muted,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        BasicTextField(
                            value = row.unitPriceText,
                            onValueChange = { next ->
                                if (enabled) {
                                    onUpdate(row.copy(unitPriceText = next.take(14)))
                                }
                            },
                            enabled = enabled,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            textStyle = MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                                textAlign = TextAlign.End,
                                color = if (hasError) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("row_price_$index"),
                        )
                    }
                }
            }

            if (canRemove) {
                IconButton(
                    onClick = onRemove,
                    enabled = enabled,
                    modifier = Modifier.testTag("row_remove_$index"),
                ) {
                    Icon(
                        imageVector = StitchIcons.Close,
                        contentDescription = stringResource(R.string.editor_remove_row_cd),
                        tint = extras.muted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        // Line 2: Compact Category Subline ("+ تصنيف" or icon + selected label) & optional line total cue when qty > 1
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = enabled, role = Role.Button) { categoryMenuExpanded = true }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                        .testTag("row_category_$index"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (row.category == null) {
                        Text(
                            text = stringResource(R.string.editor_add_category_chip),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasError) MaterialTheme.colorScheme.primary else extras.muted,
                        )
                    } else {
                        Icon(
                            imageVector = categoryIcon(row.category),
                            contentDescription = null,
                            tint = categoryAccentColor(row.category),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = categoryLabel(row.category),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Anchored Floating White Category Popover matching invoice-editor-category-selection
                DropdownMenu(
                    expanded = categoryMenuExpanded && enabled,
                    onDismissRequest = { categoryMenuExpanded = false },
                    containerColor = extras.surfacePure,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.testTag("category_picker_menu_$index"),
                ) {
                    InvoiceCategory.entries.forEach { cat ->
                        val isSelected = row.category == cat
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = categoryLabel(cat),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = categoryIcon(cat),
                                    contentDescription = null,
                                    tint = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        categoryAccentColor(cat)
                                    },
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = StitchIcons.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                onUpdate(row.copy(category = cat))
                                categoryMenuExpanded = false
                            },
                            modifier = Modifier.testTag("category_option_${index}_${cat.wireValue}"),
                        )
                    }
                }
            }

            if (lineTotalMinor != null && parsedQty > 1) {
                LtrCurrencyValue(
                    symbol = "= $currencySymbol",
                    value = FawateeriFormatters.formatMinorAmount(lineTotalMinor),
                    symbolStyle = MaterialTheme.typography.bodySmall,
                    symbolColor = extras.muted,
                    valueStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("row_line_total_$index"),
                )
            }
        }
    }
}

@Composable
private fun InlineCategoryAnalysis(
    breakdown: List<DraftCategoryAnalysis>,
    currencySymbol: String,
    modifier: Modifier = Modifier,
) {
    val extras = FawateeriThemeExtras.colors

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.editor_analysis_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (breakdown.isEmpty()) {
            Text(
                text = "أضف أسعار المنتجات لعرض توزيع الأصناف.",
                style = MaterialTheme.typography.bodySmall,
                color = extras.muted,
            )
        } else {
            // Segmented Proportional Bar (8dp height, rounded-full)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(extras.surfaceSubtle),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                breakdown.forEach { entry ->
                    val weightVal = (entry.percentage.toFloat() / 100f).coerceAtLeast(0.02f)
                    val color = entry.category?.let { categoryAccentColor(it) } ?: extras.muted
                    Box(
                        modifier = Modifier
                            .weight(weightVal)
                            .height(8.dp)
                            .background(color),
                    )
                }
            }

            // Borderless 3-column category rows
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                breakdown.forEach { entry ->
                    val dotColor = entry.category?.let { categoryAccentColor(it) } ?: extras.muted
                    val pctInt = entry.percentage.roundToInt()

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
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                            if (entry.category != null) {
                                Icon(
                                    imageVector = categoryIcon(entry.category),
                                    contentDescription = null,
                                    tint = dotColor,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Text(
                                text = entry.category?.let { categoryLabel(it) } ?: "غير مصنف",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = "$pctInt%",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp),
                            )
                        }

                        LtrCurrencyValue(
                            symbol = currencySymbol,
                            value = FawateeriFormatters.formatMinorAmount(entry.amountMinor),
                            symbolStyle = MaterialTheme.typography.bodySmall,
                            symbolColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            valueStyle = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            valueColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}
