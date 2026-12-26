package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.ReceiptLong
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import com.example.R
import com.example.auth.onGoogleSignInClicked
import com.example.ui.theme.FawateeriThemeExtras

/**
 * Optional welcome choice screen (no unsolicited auto sign-in prompt on launch — R4).
 *
 * - Primary CTA: "متابعة دون حساب" (offline-first local Guest mode).
 * - Secondary CTA: "تسجيل الدخول باستخدام Google" (explicit interactive sign-in only).
 * - Clear Arabic local-only / uninstall-risk disclosure.
 */
@Composable
fun AuthScreen(
    onAuthSuccess: () -> Unit,
    modifier: Modifier = Modifier,
    onContinueAsGuest: (() -> Unit)? = null,
    onGoogleSignInOverride: (() -> Unit)? = null,
    onBeginGoogleSignInAction: (() -> Long)? = null,
    isGoogleSignInActionStillCurrent: ((Long) -> Boolean)? = null,
    onExplicitGoogleAuthSuccess: ((Long) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val extras = FawateeriThemeExtras.colors

    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // Obsidian Brand Hero Card matching Stitch aesthetic
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = extras.navSurface,
                shadowElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ReceiptLong,
                                contentDescription = stringResource(R.string.app_name),
                                tint = extras.surfacePure,
                                modifier = Modifier.size(30.dp),
                            )
                        }

                        Surface(
                            shape = CircleShape,
                            color = extras.charcoal,
                        ) {
                            Text(
                                text = "₺ TRY",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.auth_welcome_title),
                            style = MaterialTheme.typography.displayLarge,
                            color = extras.surfacePure,
                        )
                        Text(
                            text = stringResource(R.string.auth_welcome_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = extras.muted,
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        FeatureRow(
                            icon = Icons.Rounded.AccountBalanceWallet,
                            text = stringResource(R.string.auth_feature_balance),
                        )
                        FeatureRow(
                            icon = Icons.Rounded.BarChart,
                            text = stringResource(R.string.auth_feature_analytics),
                        )
                        FeatureRow(
                            icon = Icons.Rounded.CloudDone,
                            text = stringResource(R.string.auth_feature_sync),
                        )
                    }
                }
            }

            if (errorMessage != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = extras.surfaceElevated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("auth_error_banner"),
                ) {
                    Text(
                        text = errorMessage ?: "",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            // Primary CTA: Continue without account (offline Guest mode)
            if (onContinueAsGuest != null) {
                Button(
                    onClick = {
                        errorMessage = null
                        isLoading = false
                        onContinueAsGuest()
                    },
                    enabled = !isLoading,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = extras.surfacePure,
                        disabledContainerColor = extras.charcoal,
                        disabledContentColor = extras.muted,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .testTag("continue_guest_button"),
                ) {
                    Text(
                        text = stringResource(R.string.auth_continue_guest),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    )
                }
            }

            // Secondary CTA: Explicit Google Sign-In
            if (onContinueAsGuest != null) {
                OutlinedButton(
                    onClick = {
                        errorMessage = null
                        if (onGoogleSignInOverride != null) {
                            onGoogleSignInOverride()
                        } else {
                            isLoading = true
                            val token = onBeginGoogleSignInAction?.invoke() ?: 0L
                            onGoogleSignInClicked(
                                context = context,
                                credentialManager = credentialManager,
                                onAuthSuccess = {
                                    isLoading = false
                                    if (onExplicitGoogleAuthSuccess != null) {
                                        onExplicitGoogleAuthSuccess(token)
                                    } else {
                                        onAuthSuccess()
                                    }
                                },
                                onAuthError = { msg ->
                                    isLoading = false
                                    errorMessage = msg
                                },
                                scope = scope,
                                onAuthCancelled = {
                                    isLoading = false
                                },
                                isActionStillActive = {
                                    isGoogleSignInActionStillCurrent?.invoke(token) ?: true
                                },
                            )
                        }
                    },
                    enabled = !isLoading,
                    shape = CircleShape,
                    border = BorderStroke(1.5.dp, extras.charcoal),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .testTag("google_sign_in_button"),
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.primary,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.auth_sign_in_google),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            } else {
                Button(
                    onClick = {
                        errorMessage = null
                        if (onGoogleSignInOverride != null) {
                            onGoogleSignInOverride()
                        } else {
                            isLoading = true
                            val token = onBeginGoogleSignInAction?.invoke() ?: 0L
                            onGoogleSignInClicked(
                                context = context,
                                credentialManager = credentialManager,
                                onAuthSuccess = {
                                    isLoading = false
                                    if (onExplicitGoogleAuthSuccess != null) {
                                        onExplicitGoogleAuthSuccess(token)
                                    } else {
                                        onAuthSuccess()
                                    }
                                },
                                onAuthError = { msg ->
                                    isLoading = false
                                    errorMessage = msg
                                },
                                scope = scope,
                                onAuthCancelled = {
                                    isLoading = false
                                },
                                isActionStillActive = {
                                    isGoogleSignInActionStillCurrent?.invoke(token) ?: true
                                },
                            )
                        }
                    },
                    enabled = !isLoading,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = extras.surfacePure,
                        disabledContainerColor = extras.charcoal,
                        disabledContentColor = extras.muted,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .testTag("google_sign_in_button"),
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = extras.surfacePure,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.auth_sign_in_google),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }

            // Concise honest Arabic local-only / uninstall-risk disclosure
            Text(
                text = stringResource(R.string.auth_guest_local_disclosure),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .testTag("guest_local_disclosure_text"),
            )

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun FeatureRow(
    icon: ImageVector,
    text: String,
) {
    val extras = FawateeriThemeExtras.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(extras.charcoal),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = extras.surfacePure,
        )
    }
}
