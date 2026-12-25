package com.example

import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.auth.authStateFlow
import com.example.auth.signOutUser
import com.example.data.CyclePeriod
import com.example.data.FawateeriRepository
import com.example.ui.FawateeriUiState
import com.example.ui.FawateeriViewModel
import com.example.ui.components.FloatingCapsuleBottomBar
import com.example.ui.components.MainTab
import com.example.ui.components.StitchIcons
import com.example.ui.screens.AnalyticsScreen
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.IncomeEntryScreen
import com.example.ui.screens.InvoiceEditorScreen
import com.example.ui.theme.FawateeriTheme
import com.example.ui.theme.FawateeriThemeExtras
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.light(
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
            ),
        )
        setContent {
            FawateeriTheme {
                FawateeriRoot()
            }
        }
    }
}

private sealed interface AppScreen {
    data class Main(val tab: MainTab) : AppScreen
    data class InvoiceEditor(val invoiceId: String?) : AppScreen
    data object IncomeEntry : AppScreen
}

@Composable
private fun FawateeriRoot() {
    val auth = Firebase.auth
    val currentUser by auth.authStateFlow().collectAsStateWithLifecycle(
        initialValue = auth.currentUser,
    )
    val user = currentUser

    if (user == null) {
        AuthScreen(onAuthSuccess = {})
    } else {
        key(user.uid) {
            FawateeriAuthenticatedShell(
                currentUserId = user.uid,
                userEmail = user.email,
            )
        }
    }
}

@Composable
private fun FawateeriAuthenticatedShell(
    currentUserId: String,
    userEmail: String?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val extras = FawateeriThemeExtras.colors

    val viewModel: FawateeriViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                FawateeriViewModel(FawateeriRepository(db), currentUserId)
            }
        },
    )

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isSaving by viewModel.isSaving.collectAsStateWithLifecycle()
    var currentScreen by remember { mutableStateOf<AppScreen>(AppScreen.Main(MainTab.INVOICES)) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    val onSignOut: () -> Unit = {
        signOutUser(credentialManager = credentialManager, scope = scope)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = if (currentScreen is AppScreen.Main) 88.dp else 16.dp),
            )
        },
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding)
                .statusBarsPadding(),
        ) {
            val isExpanded = maxWidth >= 600.dp

            when (val state = uiState) {
                FawateeriUiState.Loading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary,
                            strokeWidth = 3.dp,
                        )
                    }
                }

                is FawateeriUiState.Error -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = state.message,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                is FawateeriUiState.Success -> {
                    val data = state.data
                    val screen = currentScreen

                    Row(modifier = Modifier.fillMaxSize()) {
                        // Adaptive NavigationRail for expanded tablet/foldable screens
                        if (isExpanded && screen is AppScreen.Main) {
                            NavigationRail(
                                containerColor = extras.navSurface,
                                contentColor = extras.surfacePure,
                                header = {
                                    Spacer(modifier = Modifier.height(12.dp))
                                    FloatingActionButton(
                                        onClick = { currentScreen = AppScreen.InvoiceEditor(null) },
                                        shape = CircleShape,
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = extras.surfacePure,
                                        modifier = Modifier.testTag("rail_add_invoice_fab"),
                                    ) {
                                        Icon(
                                            imageVector = StitchIcons.Add,
                                            contentDescription = stringResource(R.string.nav_add_invoice_cd),
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(16.dp))
                                },
                                modifier = Modifier.fillMaxHeight(),
                            ) {
                                NavigationRailItem(
                                    selected = screen.tab == MainTab.INVOICES,
                                    onClick = { currentScreen = AppScreen.Main(MainTab.INVOICES) },
                                    icon = {
                                        Icon(
                                            imageVector = StitchIcons.ReceiptLong,
                                            contentDescription = stringResource(R.string.nav_invoices_cd),
                                            modifier = Modifier.size(22.dp),
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_invoices_cd)) },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = extras.surfacePure,
                                        selectedTextColor = extras.surfacePure,
                                        indicatorColor = MaterialTheme.colorScheme.primary,
                                        unselectedIconColor = extras.muted,
                                        unselectedTextColor = extras.muted,
                                    ),
                                )
                                NavigationRailItem(
                                    selected = screen.tab == MainTab.ANALYTICS,
                                    onClick = { currentScreen = AppScreen.Main(MainTab.ANALYTICS) },
                                    icon = {
                                        Icon(
                                            imageVector = StitchIcons.BarChart,
                                            contentDescription = stringResource(R.string.nav_analytics_cd),
                                            modifier = Modifier.size(22.dp),
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_analytics_cd)) },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = extras.surfacePure,
                                        selectedTextColor = extras.surfacePure,
                                        indicatorColor = MaterialTheme.colorScheme.primary,
                                        unselectedIconColor = extras.muted,
                                        unselectedTextColor = extras.muted,
                                    ),
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = 600.dp)
                                    .fillMaxHeight(),
                            ) {
                                when (screen) {
                                    is AppScreen.Main -> {
                                        when (screen.tab) {
                                            MainTab.INVOICES -> HomeScreen(
                                                data = data,
                                                userEmail = userEmail,
                                                onSearchQueryChanged = viewModel::onSearchQueryChanged,
                                                onPeriodSelected = viewModel::onPeriodSelected,
                                                onSortOrderChanged = viewModel::onSortOrderChanged,
                                                onInvoiceClick = { invoice ->
                                                    currentScreen = AppScreen.InvoiceEditor(invoice.id)
                                                },
                                                onAddIncomeClick = {
                                                    currentScreen = AppScreen.IncomeEntry
                                                },
                                                onSignOutClick = onSignOut,
                                            )

                                            MainTab.ANALYTICS -> AnalyticsScreen(
                                                data = data,
                                                onPeriodSelected = viewModel::onPeriodSelected,
                                                onBackToInvoices = {
                                                    currentScreen = AppScreen.Main(MainTab.INVOICES)
                                                },
                                            )
                                        }

                                        if (!isExpanded) {
                                            FloatingCapsuleBottomBar(
                                                selectedTab = screen.tab,
                                                onSelectTab = { nextTab ->
                                                    currentScreen = AppScreen.Main(nextTab)
                                                },
                                                onAddInvoiceClick = {
                                                    currentScreen = AppScreen.InvoiceEditor(null)
                                                },
                                                modifier = Modifier.align(Alignment.BottomCenter),
                                            )
                                        }
                                    }

                                    is AppScreen.InvoiceEditor -> {
                                        val editing = screen.invoiceId?.let { id ->
                                            data.allInvoices.firstOrNull { it.id == id }
                                        }
                                        InvoiceEditorScreen(
                                            editingInvoice = editing,
                                            isSaving = isSaving,
                                            onBack = {
                                                currentScreen = AppScreen.Main(MainTab.INVOICES)
                                            },
                                            onSave = { id, snapshot ->
                                                viewModel.saveInvoice(
                                                    editingInvoiceId = id,
                                                    title = snapshot.title,
                                                    amount = snapshot.amount,
                                                    categories = snapshot.categories,
                                                    hasReceiptPhoto = snapshot.hasReceiptPhoto,
                                                    receiptPhotoUri = snapshot.receiptPhotoUri,
                                                    notes = snapshot.notes,
                                                    lineItems = snapshot.lineItems,
                                                    invoiceDateMs = snapshot.invoiceDateMs,
                                                    currencyCode = snapshot.currencyCode,
                                                    customCurrencyLabel = snapshot.customCurrencyLabel,
                                                    onComplete = {
                                                        currentScreen = AppScreen.Main(MainTab.INVOICES)
                                                    },
                                                )
                                            },
                                            onDelete = { id ->
                                                viewModel.deleteInvoice(id) {
                                                    currentScreen = AppScreen.Main(MainTab.INVOICES)
                                                }
                                            },
                                        )
                                    }

                                    AppScreen.IncomeEntry -> {
                                        IncomeEntryScreen(
                                            initialPeriod = data.selectedPeriod,
                                            todayExpensesMinor = data.todayExpensesMinor,
                                            weekExpensesMinor = data.weekExpensesMinor,
                                            monthExpensesMinor = data.monthExpensesMinor,
                                            recentIncomes = data.allIncomes.reversed(),
                                            isSaving = isSaving,
                                            onBack = {
                                                currentScreen = AppScreen.Main(MainTab.INVOICES)
                                            },
                                            onSaveIncome = { amount, periodType, cycleLabel, cycleStartLabel, source ->
                                                viewModel.saveIncome(
                                                    amount = amount,
                                                    periodType = periodType,
                                                    cycleLabel = cycleLabel,
                                                    cycleStartLabel = cycleStartLabel,
                                                    source = source,
                                                    onComplete = {
                                                        currentScreen = AppScreen.Main(MainTab.INVOICES)
                                                    },
                                                )
                                            },
                                            onDeleteIncome = viewModel::deleteIncome,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
