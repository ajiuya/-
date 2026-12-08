package com.aicode.testing

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReviews
import com.aicode.feature.agent.presentation.ChatNavigationScope
import com.aicode.feature.agent.presentation.component.ChrootWriteReviewHost
import com.aicode.feature.agent.presentation.component.ChrootWriteReviewViewModel

class ChrootWriteReviewVerificationActivity : ComponentActivity() {
    // Leave the shown dialog alive so a late touch exercises the production click-time scope check.
    private var scopeCurrent = true
    private var environmentConsumed = false
    private val callbacks = mutableListOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        recordCallback("create")
        val environment = pendingEnvironment.also { pendingEnvironment = null }
        environmentConsumed = environment != null
        if (environment == null) {
            finish()
            return
        }
        val viewModel = ChrootWriteReviewViewModel(environment.reviews)
        setContent {
            AIEditorTheme {
                Surface(Modifier.fillMaxSize()) {
                    ChrootWriteReviewHost(
                        scope = environment.scope,
                        visible = true,
                        isScopeCurrent = { scopeCurrent && it == environment.scope },
                        viewModel = viewModel,
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        recordCallback("start")
    }

    override fun onResume() {
        super.onResume()
        recordCallback("resume")
    }

    override fun onPostResume() {
        super.onPostResume()
        recordCallback("postResume")
    }

    override fun onPause() {
        recordCallback("pause")
        super.onPause()
    }

    override fun onStop() {
        recordCallback("stop")
        super.onStop()
    }

    override fun onDestroy() {
        recordCallback("destroy")
        super.onDestroy()
    }

    private fun recordCallback(name: String) {
        if (callbacks.size < 16) callbacks += name
    }

    internal fun verificationState(): String {
        check(Looper.myLooper() == Looper.getMainLooper())
        return "lifecycle=${lifecycle.currentState},isFinishing=$isFinishing,isDestroyed=$isDestroyed," +
            "windowFocus=${window.decorView.hasWindowFocus()},environmentConsumed=$environmentConsumed," +
            "callbacks=${callbacks.joinToString("/")}"
    }

    internal fun invalidateNavigationScope() {
        check(Looper.myLooper() == Looper.getMainLooper())
        scopeCurrent = false
    }

    companion object {
        private class Environment(val reviews: ChrootWriteReviews, val scope: ChatNavigationScope)
        private var pendingEnvironment: Environment? = null

        internal fun prepare(reviews: ChrootWriteReviews, scope: ChatNavigationScope) {
            check(Looper.myLooper() == Looper.getMainLooper())
            check(pendingEnvironment == null)
            pendingEnvironment = Environment(reviews, scope)
        }

        internal fun clearPendingEnvironment() {
            check(Looper.myLooper() == Looper.getMainLooper())
            pendingEnvironment = null
        }
    }
}
