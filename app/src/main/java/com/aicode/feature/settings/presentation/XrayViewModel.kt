package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.settings.data.repository.ProxySettingsRepository
import com.aicode.feature.settings.domain.XrayHealth
import com.aicode.feature.settings.domain.XrayProxyManager
import com.aicode.feature.settings.domain.XrayState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal val XrayState.canRetry: Boolean
    get() = running && (health == XrayHealth.DEGRADED || health == XrayHealth.FAILED)

@HiltViewModel
internal class XrayViewModel @Inject constructor(
    private val manager: XrayProxyManager,
    manual: ProxySettingsRepository
) : ViewModel() {
    val state = manager.state
    val manualActive = manual.config.map { it.enabled && it.valid }
        .stateIn(viewModelScope, SharingStarted.Eagerly, manual.config.value.run { enabled && valid })

    fun add(links: String) = manager.add(links)
    fun replace(id: String, link: String) = manager.replace(id, link)
    fun delete(id: String?) = manager.delete(id)
    fun deleteNodes(ids: Set<String>) = manager.deleteNodes(ids)
    fun select(id: String) = manager.select(id)
    fun start() = manager.start()
    fun stop() = manager.stop()
    fun testLatency() = manager.testLatency()
    fun testAll() = manager.testAll()
    fun setEnhancedKeepalive(enabled: Boolean) = manager.setEnhancedKeepalive(enabled)
    fun setRouteChecks(enabled: Boolean) = manager.setRouteChecks(enabled)
    fun setBackup(id: String?) = manager.setBackup(id)
    fun setRestoreOnOpen(enabled: Boolean) = manager.setRestoreOnOpen(enabled)
    fun retry() = manager.retry()
}
