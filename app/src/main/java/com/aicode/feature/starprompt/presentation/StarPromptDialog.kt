package com.aicode.feature.starprompt.presentation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.TypedValue
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.aicode.R
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors

@Composable
fun StarPromptDialog(
    onGoToStar: () -> Unit,
    onSnooze: () -> Unit,
    onDismissForever: () -> Unit
) {
    val context = LocalContext.current
    val appIcon = remember(context) { loadAppIconBitmap(context) }

    Dialog(onDismissRequest = onSnooze) {
        Surface(
            modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            shape = RoundedCornerShape(Radius.xl),
            color = MaterialTheme.semanticColors.cardSurface,
            border = BorderStroke(1.dp, MaterialTheme.semanticColors.subtleBorder)
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(Spacing.xl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.lg)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    if (appIcon != null) {
                        Image(
                            bitmap = appIcon,
                            contentDescription = null,
                            modifier = Modifier.size(ICON_SIZE_DP.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
                Text(
                    text = stringResource(R.string.star_prompt_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.star_prompt_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Button(
                        onClick = onGoToStar,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(Radius.mdLarge)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            modifier = Modifier.size(Spacing.xl)
                        )
                        Spacer(Modifier.width(Spacing.sm))
                        Text(
                            text = stringResource(R.string.star_prompt_action_star),
                            textAlign = TextAlign.Center
                        )
                    }
                    TextButton(
                        onClick = onSnooze,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(Radius.mdLarge)
                    ) {
                        Text(stringResource(R.string.star_prompt_action_later))
                    }
                    TextButton(
                        onClick = onDismissForever,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(Radius.mdLarge)
                    ) {
                        Text(
                            text = stringResource(R.string.star_prompt_action_dismiss),
                            color = MaterialTheme.semanticColors.subtleText
                        )
                    }
                }
            }
        }
    }
}

private fun loadAppIconBitmap(context: Context): ImageBitmap? = runCatching {
    val pm = context.packageManager
    val drawable = pm.getApplicationInfo(context.packageName, 0).loadIcon(pm)
    val sizePx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        ICON_SIZE_DP.toFloat(),
        context.resources.displayMetrics
    ).toInt().coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(Canvas(bitmap))
    bitmap.asImageBitmap()
}.getOrNull()

private const val ICON_SIZE_DP = 48
