package com.aicode.feature.devicedebug.presentation

import androidx.lifecycle.ViewModel
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import com.aicode.feature.devicedebug.domain.DeviceSessionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@HiltViewModel
class DeviceDebugViewModel @Inject constructor(
    private val manager: DeviceSessionManager,
    private val bridge: DeviceUiBridge
) : ViewModel() {
    val activePackage: StateFlow<String?> = manager.activePackage

    private val _connected = MutableStateFlow(bridge.connected)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    fun refresh() {
        _connected.value = bridge.connected
    }

    fun stopAll() {
        manager.stopAll()
        refresh()
    }
}
