package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.FawateeriFormatters
import com.example.data.Invoice
import com.example.data.InvoiceCategory
import com.example.ui.theme.FawateeriThemeExtras

enum class MainTab {
    INVOICES,
    ANALYTICS,
}

@Composable
fun categoryIcon(category: InvoiceCategory): ImageVector = when (category) {
    InvoiceCategory.GROCERIES -> StitchIcons.ShoppingBasket
    InvoiceCategory.CLEANING -> StitchIcons.CleaningServices
    InvoiceCategory.TRANSPORT -> StitchIcons.DirectionsBus
    InvoiceCategory.SERVICES -> StitchIcons.Bolt
    InvoiceCategory.CLOTHING_SHOES -> StitchIcons.Checkroom
    InvoiceCategory.OTHER -> StitchIcons.Category
}

@Composable
fun categoryLabel(category: InvoiceCategory): String = when (category) {
    InvoiceCategory.GROCERIES -> stringResource(R.string.cat_groceries)
    InvoiceCategory.CLEANING -> stringResource(R.string.cat_cleaning)
    InvoiceCategory.TRANSPORT -> stringResource(R.string.cat_transport)
    InvoiceCategory.SERVICES -> stringResource(R.string.cat_services)
    InvoiceCategory.CLOTHING_SHOES -> stringResource(R.string.cat_clothing)
    InvoiceCategory.OTHER -> stringResource(R.string.cat_other)
}

@Composable
fun categoryAccentColor(category: InvoiceCategory): Color {
    val extras = FawateeriThemeExtras.colors
    return when (category) {
        InvoiceCategory.GROCERIES -> extras.catGroceries
        InvoiceCategory.CLEANING -> extras.catCleaning
        InvoiceCategory.TRANSPORT -> extras.catTransport
        InvoiceCategory.SERVICES -> extras.catServices
        InvoiceCategory.CLOTHING_SHOES -> extras.catClothing
        InvoiceCategory.OTHER -> extras.catOther
    }
}

@Composable
fun InvoiceListCard(
    invoice: Invoice,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extras = FawateeriThemeExtras.colors
    val parsedCats = invoice.parsedCategories()
    val displayCategoryLabel = if (invoice.isMixed()) {
        stringResource(R.string.cat_mixed)
    } else {
        categoryLabel(parsedCats.first())
    }
    val currencySymbol = invoice.displayCurrencySymbol()

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = extras.surfaceElevated,
        shadowElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("invoice_card_${invoice.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = invoice.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (invoice.hasReceiptPhoto) {
                        Icon(
                            imageVector = StitchIcons.PhotoCamera,
                            contentDescription = stringResource(R.string.receipt_photo_attached_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .testTag("invoice_card_categories_${invoice.id}"),
                    ) {
                        val iconSize = if (parsedCats.size >= 5) 12.dp else 15.dp
                        parsedCats.forEach { cat ->
                            Icon(
                                imageVector = categoryIcon(cat),
                                contentDescription = categoryLabel(cat),
                                tint = extras.charcoal,
                                modifier = Modifier.size(iconSize),
                            )
                        }
                        Spacer(modifier = Modifier.width(2.dp))
                        Text(
                            text = displayCategoryLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }

                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )

                    Text(
                        text = FawateeriFormatters.formatArabicDayMonth(invoice.invoiceDateMs),
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            val exactAmountDisplay = invoice.resolvedAmountMinor()
                ?.let { FawateeriFormatters.formatExactMinor(it) }
                ?: FawateeriFormatters.formatExactAmount(invoice.amount)

            LtrCurrencyValue(
                symbol = currencySymbol,
                value = exactAmountDisplay,
                symbolStyle = MaterialTheme.typography.labelMedium,
                symbolColor = extras.charcoal,
                valueStyle = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                valueColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("invoice_card_amount_${invoice.id}"),
            )
        }
    }
}

@Composable
fun FloatingCapsuleBottomBar(
    selectedTab: MainTab,
    onSelectTab: (MainTab) -> Unit,
    onAddInvoiceClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extras = FawateeriThemeExtras.colors

    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = extras.navSurface,
            shadowElevation = 14.dp,
            modifier = Modifier.testTag("floating_capsule_nav"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // Start (Physical Right in RTL): Invoices
                CapsuleNavTabButton(
                    icon = StitchIcons.ReceiptLong,
                    contentDescription = stringResource(R.string.nav_invoices_cd),
                    selected = selectedTab == MainTab.INVOICES,
                    onClick = { onSelectTab(MainTab.INVOICES) },
                    testTag = "nav_tab_invoices",
                )

                // Center: Elevated Vermilion Add Invoice FAB
                Surface(
                    onClick = onAddInvoiceClick,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("nav_add_invoice_fab"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = StitchIcons.Add,
                            contentDescription = stringResource(R.string.nav_add_invoice_cd),
                            tint = extras.surfacePure,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }

                // End (Physical Left in RTL): Analytics
                CapsuleNavTabButton(
                    icon = StitchIcons.BarChart,
                    contentDescription = stringResource(R.string.nav_analytics_cd),
                    selected = selectedTab == MainTab.ANALYTICS,
                    onClick = { onSelectTab(MainTab.ANALYTICS) },
                    testTag = "nav_tab_analytics",
                )
            }
        }
    }
}

@Composable
private fun CapsuleNavTabButton(
    icon: ImageVector,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
) {
    val extras = FawateeriThemeExtras.colors
    IconButton(
        onClick = onClick,
        modifier = Modifier.testTag(testTag),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (selected) extras.surfacePure else extras.muted,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent),
            )
        }
    }
}

@Composable
fun CircularHeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    isActive: Boolean = false,
) {
    val extras = FawateeriThemeExtras.colors
    IconButton(
        onClick = onClick,
        modifier = modifier.testTag(testTag),
    ) {
        Surface(
            shape = CircleShape,
            color = if (isActive) extras.navSurface else extras.surfacePure,
            shadowElevation = 2.dp,
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = if (isActive) extras.surfacePure else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}
