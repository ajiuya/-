package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import com.aicode.feature.settings.domain.XrayProxyManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class XrayViewModel @Inject constructor(private val manager: XrayProxyManager) : ViewModel() {
    val state = manager.state

    fun save(link: String) = manager.save(link)
    fun delete() = manager.delete()
    fun start() = manager.start()
    fun stop() = manager.stop()
    fun testLatency() = manager.testLatency()
}
