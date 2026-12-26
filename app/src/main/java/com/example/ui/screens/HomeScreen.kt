package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.CyclePeriod
import com.example.data.DashboardData
import com.example.data.FawateeriFormatters
import com.example.data.Invoice
import com.example.data.InvoiceSortOrder
import com.example.ui.components.BalanceIncomeCarousel
import com.example.ui.components.CircularHeaderIconButton
import com.example.ui.components.InvoiceListCard
import com.example.ui.components.StitchIcons
import com.example.ui.theme.FawateeriThemeExtras

@Composable
fun HomeScreen(
    data: DashboardData,
    userEmail: String?,
    onSearchQueryChanged: (String) -> Unit,
    onPeriodSelected: (CyclePeriod) -> Unit,
    onSortOrderChanged: (InvoiceSortOrder) -> Unit,
    onInvoiceClick: (Invoice) -> Unit,
    onAddIncomeClick: () -> Unit,
    onSignOutClick: () -> Unit,
    modifier: Modifier = Modifier,
    isGuestMode: Boolean = false,
    syncStatusLabel: String? = null,
    canRetrySync: Boolean = false,
    hasPendingGuestTransfer: Boolean = false,
    onSignInForSyncClick: (() -> Unit)? = null,
    onRetrySyncClick: (() -> Unit)? = null,
    onOpenGuestTransferClick: (() -> Unit)? = null,
) {
    val extras = FawateeriThemeExtras.colors
    var searchExpanded by rememberSaveable { mutableStateOf(data.searchQuery.isNotEmpty()) }
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var accountMenuExpanded by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("home_invoice_list"),
        contentPadding = PaddingValues(
            start = 20.dp,
            end = 20.dp,
            top = 12.dp,
            bottom = 120.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        // Header + Collapsible Search Field matching Stitch home/code.html
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CircularHeaderIconButton(
                            icon = StitchIcons.Search,
                            contentDescription = stringResource(R.string.search_button_cd),
                            onClick = {
                                searchExpanded = !searchExpanded
                                if (!searchExpanded) {
                                    onSearchQueryChanged("")
                                }
                            },
                            isActive = searchExpanded,
                            testTag = "search_toggle_button",
                        )

                        Box {
                            CircularHeaderIconButton(
                                icon = Icons.Rounded.Person,
                                contentDescription = stringResource(R.string.account_menu_cd),
                                onClick = { accountMenuExpanded = true },
                                testTag = "account_menu_button",
                            )
                            DropdownMenu(
                                expanded = accountMenuExpanded,
                                onDismissRequest = { accountMenuExpanded = false },
                                containerColor = extras.surfacePure,
                            ) {
                                if (isGuestMode) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = stringResource(R.string.guest_mode_label),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        },
                                        onClick = { accountMenuExpanded = false },
                                        enabled = false,
                                        modifier = Modifier.testTag("guest_mode_menu_status"),
                                    )
                                    if (onSignInForSyncClick != null) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.guest_sign_in_for_sync),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Rounded.Login,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            onClick = {
                                                accountMenuExpanded = false
                                                onSignInForSyncClick()
                                            },
                                            modifier = Modifier.testTag("guest_sign_in_sync_menu_item"),
                                        )
                                    }
                                } else {
                                    if (!userEmail.isNullOrBlank()) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = userEmail,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            },
                                            onClick = { accountMenuExpanded = false },
                                            enabled = false,
                                        )
                                    }
                                    if (!syncStatusLabel.isNullOrBlank()) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = syncStatusLabel,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            },
                                            onClick = { accountMenuExpanded = false },
                                            enabled = false,
                                            modifier = Modifier.testTag("sync_status_menu_item"),
                                        )
                                    }
                                    if (canRetrySync && onRetrySyncClick != null) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.sync_retry_now),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Rounded.CloudSync,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurface,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            onClick = {
                                                accountMenuExpanded = false
                                                onRetrySyncClick()
                                            },
                                            modifier = Modifier.testTag("retry_sync_menu_item"),
                                        )
                                    }
                                    if (hasPendingGuestTransfer && onOpenGuestTransferClick != null) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.guest_transfer_menu_action),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Rounded.DriveFileMove,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurface,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            onClick = {
                                                accountMenuExpanded = false
                                                onOpenGuestTransferClick()
                                            },
                                            modifier = Modifier.testTag("open_guest_transfer_menu_item"),
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = stringResource(R.string.account_sign_out),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.Logout,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        onClick = {
                                            accountMenuExpanded = false
                                            onSignOutClick()
                                        },
                                        modifier = Modifier.testTag("account_sign_out_menu_item"),
                                    )
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = searchExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = extras.surfacePure,
                        shadowElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = StitchIcons.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                            Box(modifier = Modifier.weight(1f)) {
                                if (data.searchQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.search_placeholder),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                BasicTextField(
                                    value = data.searchQuery,
                                    onValueChange = onSearchQueryChanged,
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("home_search_input"),
                                )
                            }
                            if (data.searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { onSearchQueryChanged("") },
                                    modifier = Modifier.testTag("clear_search_button"),
                                ) {
                                    Icon(
                                        imageVector = StitchIcons.Close,
                                        contentDescription = stringResource(R.string.clear_search_cd),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Swipeable Obsidian Balance & Income History Carousel
        item(key = "carousel") {
            BalanceIncomeCarousel(
                data = data,
                onPeriodSelected = onPeriodSelected,
                onAddIncomeClick = onAddIncomeClick,
            )
        }

        // Recent Invoices Header ("أحدث الفواتير" + count below + sort button on physical left)
        item(key = "recent_header") {
            val countLabel = FawateeriFormatters.formatArabicInvoiceCount(data.filteredInvoices.size)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.recent_invoices_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = countLabel,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("recent_invoices_count"),
                    )
                }

                Box {
                    CircularHeaderIconButton(
                        icon = StitchIcons.SwapVert,
                        contentDescription = stringResource(R.string.sort_invoices_cd),
                        onClick = { sortMenuExpanded = true },
                        testTag = "sort_invoices_button",
                    )

                    DropdownMenu(
                        expanded = sortMenuExpanded,
                        onDismissRequest = { sortMenuExpanded = false },
                        containerColor = extras.surfacePure,
                    ) {
                        SortMenuItem(
                            label = stringResource(R.string.sort_newest),
                            selected = data.sortOrder == InvoiceSortOrder.NEWEST,
                            tag = "sort_option_newest",
                            onClick = {
                                onSortOrderChanged(InvoiceSortOrder.NEWEST)
                                sortMenuExpanded = false
                            },
                        )
                        SortMenuItem(
                            label = stringResource(R.string.sort_highest),
                            selected = data.sortOrder == InvoiceSortOrder.HIGHEST_AMOUNT,
                            tag = "sort_option_highest",
                            onClick = {
                                onSortOrderChanged(InvoiceSortOrder.HIGHEST_AMOUNT)
                                sortMenuExpanded = false
                            },
                        )
                        SortMenuItem(
                            label = stringResource(R.string.sort_lowest),
                            selected = data.sortOrder == InvoiceSortOrder.LOWEST_AMOUNT,
                            tag = "sort_option_lowest",
                            onClick = {
                                onSortOrderChanged(InvoiceSortOrder.LOWEST_AMOUNT)
                                sortMenuExpanded = false
                            },
                        )
                    }
                }
            }
        }

        // Invoice List or Honest Empty State
        if (data.filteredInvoices.isEmpty()) {
            item(key = "empty_state") {
                val isSearching = data.searchQuery.isNotBlank()
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = extras.surfaceElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("home_empty_state"),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .background(extras.surfaceSubtle, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isSearching) StitchIcons.Search else StitchIcons.ReceiptLong,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Text(
                            text = stringResource(
                                if (isSearching) R.string.empty_search_title else R.string.empty_invoices_title
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(
                                if (isSearching) R.string.empty_search_body else R.string.empty_invoices_body
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            items(
                items = data.filteredInvoices,
                key = { it.id },
            ) { invoice ->
                InvoiceListCard(
                    invoice = invoice,
                    onClick = { onInvoiceClick(invoice) },
                )
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun SortMenuItem(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        },
        trailingIcon = if (selected) {
            {
                Icon(
                    imageVector = StitchIcons.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            null
        },
        onClick = onClick,
        modifier = Modifier.testTag(tag),
    )
}
