package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.MARKDOWN_MAX_EDGE
import com.aicode.core.ui.THUMBNAIL_MAX_EDGE
import com.aicode.feature.settings.data.remote.SponsorMethod
import com.aicode.feature.settings.data.remote.SponsorUser
import com.aicode.feature.settings.data.remote.sponsorHttpUrl
import com.aicode.feature.settings.presentation.SponsorUiState
import com.aicode.feature.settings.presentation.SponsorViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.ExternalLink
import compose.icons.feathericons.Globe
import compose.icons.feathericons.Heart
import compose.icons.feathericons.Link
import compose.icons.feathericons.User
import compose.icons.feathericons.Users
import java.util.Locale

@Composable
internal fun SponsorSectionHost(viewModel: SponsorViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val imageLoader = remember(scope) { SponsorImageLoader(scope) }
    DisposableEffect(imageLoader) {
        val registration = imageLoader.registerForMemoryPressure()
        onDispose { registration.close() }
    }
    LaunchedEffect(viewModel) { viewModel.fetchLatest() }
    SponsorSection(state, onRetry = { viewModel.refresh() }, imageLoader = imageLoader)
}

@Composable
internal fun SponsorSection(
    state: SponsorUiState,
    onRetry: () -> Unit,
    imageLoader: SponsorImageLoader
) {
    val context = LocalContext.current
    val languageTag = LocalConfiguration.current.locales[0].toLanguageTag()
    var activeQrMethod by remember { mutableStateOf<SponsorMethod?>(null) }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(64.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Spacing.lg,
            end = Spacing.lg,
            top = Spacing.xs,
            bottom = Spacing.xl
        ),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        item(key = "upstream_description", span = { GridItemSpan(maxLineSpan) }) {
            Text(
                text = stringResource(R.string.sponsor_upstream_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
            )
        }
        item(key = "methods_header", span = { GridItemSpan(maxLineSpan) }) {
            SettingsGroupHeader(text = stringResource(R.string.sponsor_methods_header))
        }
        itemsIndexed(
            items = state.methods,
            key = { index, method -> "method:$index:${method.id}" },
            span = { _, _ -> GridItemSpan(maxLineSpan) }
        ) { index, method ->
            val url = sponsorHttpUrl(method.url)?.toString()
            val qr = sponsorHttpUrl(method.qrImageUrl)?.toString()
            LazyGroupItem(index, state.methods.lastIndex) {
                SettingsRow(
                    icon = resolveMethodIcon(method),
                    title = resolveMethodTitle(method, languageTag),
                    subtitle = resolveLocalizedMap(method.subtitle, languageTag),
                    onClick = if (qr != null || url != null) {
                        {
                            if (qr != null) activeQrMethod = method
                            else if (url != null) openUrl(context, url)
                        }
                    } else null
                )
            }
        }
        if (state.errorMessage != null) {
            item(key = "refresh_error", span = { GridItemSpan(maxLineSpan) }) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(Spacing.md),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(state.errorMessage),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    TextButton(onClick = onRetry, enabled = !state.isRefreshing) {
                        Text(stringResource(R.string.common_retry))
                    }
                }
            }
        }
        item(key = "users_header", span = { GridItemSpan(maxLineSpan) }) {
            SettingsGroupHeader(text = stringResource(R.string.sponsor_users_header))
        }
        if (state.isRefreshing) {
            item(key = "refreshing", span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                }
            }
        } else if (state.users.isEmpty()) {
            item(key = "users_empty", span = { GridItemSpan(maxLineSpan) }) {
                SettingsEmptyState(
                    icon = FeatherIcons.Users,
                    title = stringResource(R.string.sponsor_users_empty_title),
                    hint = stringResource(R.string.sponsor_users_empty_hint),
                    modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl),
                    actions = {
                        if (state.errorMessage == null) {
                            TextButton(onClick = onRetry) { Text(stringResource(R.string.common_retry)) }
                        }
                    }
                )
            }
        }
        itemsIndexed(state.users, key = { index, user -> "user:$index:${user.name}" }) { _, user ->
            SponsorUserGridItem(user, imageLoader) {
                sponsorHttpUrl(user.url)?.let { openUrl(context, it.toString()) }
            }
        }
    }

    activeQrMethod?.let { method ->
        SponsorQrDialog(
            method = method,
            title = resolveMethodTitle(method, languageTag),
            imageLoader = imageLoader,
            onDismiss = { activeQrMethod = null },
            onOpenUrl = { url -> sponsorHttpUrl(url)?.let { openUrl(context, it.toString()) } }
        )
    }
}

@Composable
private fun SponsorUserGridItem(user: SponsorUser, imageLoader: SponsorImageLoader, onClick: () -> Unit) {
    val clickable = sponsorHttpUrl(user.url) != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .then(if (clickable) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = Spacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        SponsorAvatar(user.avatar, user.name, imageLoader)
        Spacer(Modifier.height(Spacing.xs))
        Text(
            text = user.name,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SponsorAvatar(avatarUrl: String?, description: String, imageLoader: SponsorImageLoader) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, avatarUrl, imageLoader) {
        value = null
        value = imageLoader.load(avatarUrl, THUMBNAIL_MAX_EDGE)
    }
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(MaterialTheme.semanticColors.cardSurface)
            .border(0.75.dp, MaterialTheme.semanticColors.subtleBorder, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(loaded, contentDescription = description, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(
                imageVector = FeatherIcons.User,
                contentDescription = description,
                tint = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun SponsorQrDialog(
    method: SponsorMethod,
    title: String,
    imageLoader: SponsorImageLoader,
    onDismiss: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val qrUrl = sponsorHttpUrl(method.qrImageUrl)?.toString()
    val link = sponsorHttpUrl(method.url)?.toString()
    var attempt by remember(qrUrl) { mutableIntStateOf(0) }
    val state by produceState<Pair<Boolean, ImageBitmap?>>(initialValue = true to null, qrUrl, attempt, imageLoader) {
        value = true to null
        value = false to imageLoader.load(qrUrl, MARKDOWN_MAX_EDGE)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.sm),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val (loading, bitmap) = state
                when {
                    loading -> CircularProgressIndicator(modifier = Modifier.size(32.dp), strokeWidth = 2.5.dp)
                    bitmap != null -> Image(
                        bitmap = bitmap,
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(220.dp).clip(RoundedCornerShape(Radius.md))
                    )
                    else -> {
                        Text(
                            text = stringResource(R.string.sponsor_qr_load_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.sponsor_image_retry)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) }
        },
        dismissButton = {
            if (link != null) {
                TextButton(onClick = { onOpenUrl(link) }) { Text(stringResource(R.string.sponsor_open_link)) }
            }
        }
    )
}

@Composable
private fun resolveMethodTitle(method: SponsorMethod, languageTag: String): String {
    resolveLocalizedMap(method.name, languageTag)?.let { return it }
    return when (method.id.lowercase(Locale.ROOT)) {
        "afdian" -> stringResource(R.string.sponsor_method_afdian)
        "wechat" -> stringResource(R.string.sponsor_method_wechat)
        else -> method.id
    }
}

internal fun resolveLocalizedMap(values: Map<String, String>, languageTag: String): String? {
    val normalized = values.entries.filter { it.value.isNotBlank() }.associate {
        it.key.replace('_', '-').lowercase(Locale.ROOT) to it.value
    }
    val tag = languageTag.replace('_', '-').lowercase(Locale.ROOT)
    return normalized[tag] ?: normalized[tag.substringBefore('-')] ?: normalized["zh"]
        ?: normalized["en"] ?: normalized.values.firstOrNull()
}

private fun resolveMethodIcon(method: SponsorMethod): ImageVector =
    when ((method.icon ?: method.id).lowercase(Locale.ROOT)) {
        "heart", "afdian" -> FeatherIcons.Heart
        "link", "wechat" -> FeatherIcons.Link
        "external", "external-link" -> FeatherIcons.ExternalLink
        else -> FeatherIcons.Globe
    }
