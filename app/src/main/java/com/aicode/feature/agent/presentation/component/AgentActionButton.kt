package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aicode.core.theme.Radius
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.appPressFeedback

internal enum class AgentActionTone {
    Neutral,
    Success,
    Danger
}

@Composable
internal fun AgentActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: AgentActionTone = AgentActionTone.Neutral,
    adaptiveHeight: Boolean = false
) {
    val shape = RoundedCornerShape(Radius.sm)
    val interactionSource = remember { MutableInteractionSource() }
    val success = MaterialTheme.semanticColors.success
    val (container, content, border) = when (tone) {
        AgentActionTone.Success -> Triple(
            if (enabled) success else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            if (enabled) MaterialTheme.semanticColors.onSuccess else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            if (enabled) success else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        )
        AgentActionTone.Danger -> Triple(
            if (enabled) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            if (enabled) MaterialTheme.colorScheme.error.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        )
        AgentActionTone.Neutral -> Triple(
            if (enabled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f),
            if (enabled) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
        )
    }

    Box(
        modifier = modifier
            .then(if (adaptiveHeight) Modifier.heightIn(min = 44.dp) else Modifier.height(44.dp))
            .clickable(enabled = enabled, interactionSource = interactionSource, indication = null, onClick = onClick)
            .appPressFeedback(interactionSource, enabled)
            .clip(shape)
            .background(container)
            .border(1.dp, border, shape)
            .padding(horizontal = Spacing.xs, vertical = if (adaptiveHeight) Spacing.sm else 0.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            modifier = if (adaptiveHeight) Modifier.fillMaxWidth() else Modifier,
            color = content,
            fontWeight = FontWeight.Medium,
            maxLines = if (adaptiveHeight) Int.MAX_VALUE else 1,
            textAlign = if (adaptiveHeight) TextAlign.Center else TextAlign.Unspecified
        )
    }
}
