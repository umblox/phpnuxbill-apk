package com.phpnuxbill.mobile.feature.dashboard.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.phpnuxbill.mobile.core.datastore.SessionStorage
import com.phpnuxbill.mobile.core.i18n.AppLanguage
import com.phpnuxbill.mobile.core.model.ApiResult
import com.phpnuxbill.mobile.core.model.AppThemeMode
import com.phpnuxbill.mobile.core.model.UiState
import com.phpnuxbill.mobile.feature.dashboard.data.DashboardRepository
import com.phpnuxbill.mobile.feature.dashboard.model.DashboardData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DashboardViewModel(
    private val dashboardRepository: DashboardRepository,
    private val sessionStorage: SessionStorage
) : ViewModel() {

    private val _uiState = MutableStateFlow<UiState<DashboardData>>(UiState.Loading)
    val uiState: StateFlow<UiState<DashboardData>> = _uiState.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isChangingPassword = MutableStateFlow(false)
    val isChangingPassword: StateFlow<Boolean> = _isChangingPassword.asStateFlow()

    private val _accountMessage = MutableStateFlow<String?>(null)
    val accountMessage: StateFlow<String?> = _accountMessage.asStateFlow()

    // State internal untuk Hybrid 3-Layer Silent Sync
    private var isFetchInFlight = false
    private var isPulseInFlight = false
    private var isDirty = false
    private var lastFullSyncAtMs = 0L
    private var lastResumeCheckAtMs = 0L
    private var lastPulseSignature = ""

    init {
        loadDashboard(isPullRefresh = false)
    }

    fun clearAccountMessage() {
        _accountMessage.value = null
    }

    fun markDirty() {
        isDirty = true
    }

    fun loadDashboard(isPullRefresh: Boolean = false) {
        if (isFetchInFlight && !isPullRefresh) return
        viewModelScope.launch {
            isFetchInFlight = true
            try {
                if (isPullRefresh) {
                    _isRefreshing.value = true
                } else if (_uiState.value !is UiState.Success) {
                    _uiState.value = UiState.Loading
                }

                when (val res = dashboardRepository.fetchAdminDashboard()) {
                    is ApiResult.Success -> {
                        _uiState.value = UiState.Success(res.data)
                        lastFullSyncAtMs = System.currentTimeMillis()
                        isDirty = false
                    }
                    is ApiResult.Error -> {
                        if (res.isUnauthorized) {
                            sessionStorage.clearActiveToken()
                        } else if (_uiState.value !is UiState.Success) {
                            _uiState.value = UiState.Error(res.message)
                        }
                    }
                }
            } finally {
                _isRefreshing.value = false
                isFetchInFlight = false
            }

            // Sinkronkan baseline signature pulse diam-diam agar cek berkala berikutnya langsung akurat
            if (_uiState.value is UiState.Success) {
                syncPulseBaselineSilently()
            }
        }
    }

    /**
     * Lapis 1: Pembaruan diam-diam tanpa spinner/layar loading (dipicu setelah tutup struk,
     * simpan pengaturan, atau kembali ke Beranda dari menu lain).
     */
    fun refreshSilently(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && !isDirty && (now - lastFullSyncAtMs) < SILENT_COOLDOWN_MS) return
        if (isFetchInFlight) return

        viewModelScope.launch {
            isFetchInFlight = true
            try {
                when (val res = dashboardRepository.fetchAdminDashboard()) {
                    is ApiResult.Success -> {
                        _uiState.value = UiState.Success(res.data)
                        lastFullSyncAtMs = System.currentTimeMillis()
                        isDirty = false
                    }
                    is ApiResult.Error -> {
                        if (res.isUnauthorized) {
                            sessionStorage.clearActiveToken()
                        }
                    }
                }
            } finally {
                isFetchInFlight = false
            }

            if (_uiState.value is UiState.Success) {
                syncPulseBaselineSilently()
            }
        }
    }

    /**
     * Lapis 2: Dipicu saat aplikasi kembali aktif di layar (ON_RESUME),
     * dengan throttle 15 detik agar hemat koneksi & tidak dobel request.
     */
    fun onAppResumed() {
        val now = System.currentTimeMillis()
        if (isDirty) {
            refreshSilently(force = true)
            return
        }
        if ((now - lastResumeCheckAtMs) < RESUME_THROTTLE_MS) return
        if ((now - lastFullSyncAtMs) < RESUME_THROTTLE_MS) return
        lastResumeCheckAtMs = now
        checkPulseAndRefreshIfChanged(fallbackRefreshOnUnsupportedServer = true)
    }

    /**
     * Lapis 3: Cek signature mikro (~3ms) ke endpoint admin_dashboard_pulse.
     * Hanya memanggil admin_dashboard penuh jika terdeteksi ada transaksi / perubahan baru.
     */
    fun checkPulseAndRefreshIfChanged(fallbackRefreshOnUnsupportedServer: Boolean = false) {
        if (isFetchInFlight || isPulseInFlight) return
        if (_uiState.value !is UiState.Success) return

        viewModelScope.launch {
            isPulseInFlight = true
            var shouldFullRefresh = false
            try {
                when (val res = dashboardRepository.fetchDashboardPulse()) {
                    is ApiResult.Success -> {
                        val sig = res.data.trim()
                        if (sig.isNotBlank()) {
                            if (lastPulseSignature.isBlank()) {
                                lastPulseSignature = sig
                            } else if (sig != lastPulseSignature) {
                                lastPulseSignature = sig
                                shouldFullRefresh = true
                            }
                        } else if (fallbackRefreshOnUnsupportedServer) {
                            // Fallback aman bila server PHP belum diperbarui ke Batch A
                            shouldFullRefresh = true
                        }
                    }
                    is ApiResult.Error -> {
                        if (res.isUnauthorized) {
                            sessionStorage.clearActiveToken()
                        }
                    }
                }
            } finally {
                isPulseInFlight = false
            }

            if (shouldFullRefresh) {
                refreshSilently(force = true)
            }
        }
    }

    private fun syncPulseBaselineSilently() {
        if (isPulseInFlight) return
        viewModelScope.launch {
            isPulseInFlight = true
            try {
                when (val res = dashboardRepository.fetchDashboardPulse()) {
                    is ApiResult.Success -> {
                        if (res.data.isNotBlank()) {
                            lastPulseSignature = res.data.trim()
                        }
                    }
                    is ApiResult.Error -> Unit
                }
            } finally {
                isPulseInFlight = false
            }
        }
    }

    fun changeAdminPassword(
        currentPassword: String,
        newPassword: String,
        confirmPassword: String,
        onSuccess: () -> Unit
    ) {
        if (_isChangingPassword.value) return
        viewModelScope.launch {
            _isChangingPassword.value = true
            when (
                val res = dashboardRepository.changeAdminPassword(
                    currentPassword = currentPassword,
                    newPassword = newPassword,
                    confirmPassword = confirmPassword
                )
            ) {
                is ApiResult.Success -> {
                    _isChangingPassword.value = false
                    _accountMessage.value = res.message
                    onSuccess()
                }
                is ApiResult.Error -> {
                    _isChangingPassword.value = false
                    _accountMessage.value = res.message
                }
            }
        }
    }

    fun setAppLanguage(language: AppLanguage) {
        viewModelScope.launch {
            sessionStorage.setLanguage(language.code)
        }
    }

    fun setAppThemeMode(mode: AppThemeMode) {
        viewModelScope.launch {
            sessionStorage.setThemeMode(mode)
        }
    }

    class Factory(
        private val dashboardRepository: DashboardRepository,
        private val sessionStorage: SessionStorage
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DashboardViewModel(
                dashboardRepository = dashboardRepository,
                sessionStorage = sessionStorage
            ) as T
        }
    }

    companion object {
        private const val SILENT_COOLDOWN_MS = 3_000L
        private const val RESUME_THROTTLE_MS = 15_000L
    }
}
