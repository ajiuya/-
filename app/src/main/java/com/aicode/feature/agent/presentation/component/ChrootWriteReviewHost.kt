package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.feature.agent.domain.container.chroot.ChrootPendingWriteReview
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteOp
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReview
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReviews
import com.aicode.feature.agent.presentation.ChatNavigationScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class ChrootWriteReviewViewModel @Inject constructor(private val reviews: ChrootWriteReviews) : ViewModel() {
    val pending = reviews.pending

    fun resolve(sessionId: String, shown: ChrootPendingWriteReview, allowOnce: Boolean) =
        reviews.resolve(sessionId, shown, allowOnce)
}

/** Click, dismiss and pause/dispose can arrive for the same dialog before the next frame. */
internal class DisplayedWriteReview(
    private val sessionId: String,
    private val shown: ChrootPendingWriteReview,
    private val canAllow: () -> Boolean,
    private val resolve: (String, ChrootPendingWriteReview, Boolean) -> Boolean,
) {
    private var decided = false

    fun decide(allowOnce: Boolean) {
        if (decided) return
        decided = true
        resolve(sessionId, shown, allowOnce && canAllow())
    }
}

@Composable
internal fun ChrootWriteReviewHost(
    scope: ChatNavigationScope,
    visible: Boolean,
    isScopeCurrent: (ChatNavigationScope) -> Boolean,
    viewModel: ChrootWriteReviewViewModel = hiltViewModel(),
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateAsState()
    val panelVisible by rememberUpdatedState(visible)
    if (!visible || state != Lifecycle.State.RESUMED || !isScopeCurrent(scope)) return

    val pending by viewModel.pending.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val shown = pending.firstOrNull { it.sessionId == scope.sessionId } ?: return
    // The native review number and even all display fields can repeat on another launch.
    key(scope, shown, lifecycle, viewModel) {
        val decision = remember {
            DisplayedWriteReview(scope.sessionId, shown, canAllow = {
                panelVisible && lifecycle.currentState == Lifecycle.State.RESUMED && isScopeCurrent(scope)
            }, resolve = viewModel::resolve)
        }
        LifecycleResumeEffect(decision) {
            onPauseOrDispose { decision.decide(allowOnce = false) }
        }
        ChrootWriteReviewDialog(shown.review, decision::decide)
    }
}

@Composable
private fun ChrootWriteReviewDialog(review: ChrootWriteReview, onDecision: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onDecision(false) },
        title = {
            Text(stringResource(R.string.chat_chroot_write_review_title), Modifier.semantics { heading() })
        },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                Text(when (review.op) {
                    ChrootWriteOp.PWRITE -> stringResource(R.string.chat_chroot_write_review_pwrite, review.offset, review.size)
                    ChrootWriteOp.TRUNCATE -> stringResource(R.string.chat_chroot_write_review_truncate, review.offset)
                })
                Text(stringResource(R.string.chat_chroot_write_review_target), style = MaterialTheme.typography.labelLarge)
                Text(review.path, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
        },
        dismissButton = {
            TextButton(onClick = { onDecision(false) }) { Text(stringResource(R.string.chat_perm_deny)) }
        },
        confirmButton = {
            TextButton(onClick = { onDecision(true) }) { Text(stringResource(R.string.chat_perm_allow_once)) }
        },
    )
}
