package com.phpnuxbill.mobile.feature.auth.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.phpnuxbill.mobile.BuildConfig
import com.phpnuxbill.mobile.core.datastore.DataStoreSessionStorage
import com.phpnuxbill.mobile.core.datastore.SessionStorage
import com.phpnuxbill.mobile.core.i18n.AppLanguage
import com.phpnuxbill.mobile.core.model.ApiResult
import com.phpnuxbill.mobile.core.model.MaintenanceInfo
import com.phpnuxbill.mobile.core.model.ServerProfile
import com.phpnuxbill.mobile.core.model.SessionState
import com.phpnuxbill.mobile.core.model.UserRole
import com.phpnuxbill.mobile.feature.auth.data.AuthRepository
import com.phpnuxbill.mobile.feature.auth.model.LoginUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AuthViewModel(
    private val authRepository: AuthRepository,
    private val sessionStorage: SessionStorage
) : ViewModel() {

    private val isCustomerOnly: Boolean = BuildConfig.IS_CUSTOMER_ONLY
    private val injectedServerUrl: String = DataStoreSessionStorage.normalizeServerUrl(BuildConfig.DEFAULT_SERVER_URL)
    private val lockServerUrl: Boolean = BuildConfig.LOCK_SERVER_URL && injectedServerUrl.isNotBlank()

    private var lastAutoProbedUrl: String = ""

    val bootstrapSession: StateFlow<SessionState?> = sessionStorage.sessionFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = null
        )

    val sessionState: StateFlow<SessionState> = bootstrapSession
        .map { it ?: SessionState() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = SessionState()
        )

    val maintenanceState: StateFlow<MaintenanceInfo?> = authRepository.maintenanceState

    private val _isRecheckingMaintenance = MutableStateFlow(false)
    val isRecheckingMaintenance: StateFlow<Boolean> = _isRecheckingMaintenance.asStateFlow()

    private val _uiState = MutableStateFlow(
        LoginUiState(
            serverUrl = injectedServerUrl,
            selectedRole = if (isCustomerOnly) UserRole.CUSTOMER else UserRole.ADMIN
        )
    )
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            bootstrapSession.filterNotNull().collect { session ->
                var urlToAutoProbe = ""

                _uiState.update { current ->
                    val sessionUrl = DataStoreSessionStorage.normalizeServerUrl(session.activeServerUrl)
                    val resolvedUrl = when {
                        lockServerUrl -> injectedServerUrl
                        current.serverUrl.isNotBlank() -> current.serverUrl
                        sessionUrl.isNotBlank() -> sessionUrl
                        else -> injectedServerUrl
                    }

                    val canReuseSessionUser = !isCustomerOnly || session.role == UserRole.CUSTOMER
                    val shouldFillUser = canReuseSessionUser &&
                        current.username.isBlank() &&
                        session.username.isNotBlank()

                    val resolvedRole = when {
                        isCustomerOnly -> UserRole.CUSTOMER
                        shouldFillUser -> session.role
                        else -> current.selectedRole
                    }

                    val filteredServers = session.savedServers.filter { profile ->
                        val roleOk = !isCustomerOnly || profile.role == UserRole.CUSTOMER
                        val urlOk = !lockServerUrl || DataStoreSessionStorage.normalizeServerUrl(profile.serverUrl)
                            .equals(injectedServerUrl, ignoreCase = true)
                        roleOk && urlOk
                    }

                    if (!session.isLoggedIn && resolvedUrl.isNotBlank() && lastAutoProbedUrl != resolvedUrl) {
                        urlToAutoProbe = resolvedUrl
                    }

                    current.copy(
                        serverUrl = resolvedUrl,
                        companyName = session.effectiveCompanyName,
                        currencyCode = session.currencyCode,
                        serverLogoUrl = session.serverLogoUrl,
                        customLocalLogoPath = session.customLocalLogoPath,
                        username = if (shouldFillUser) session.username else current.username,
                        selectedRole = resolvedRole,
                        savedServers = filteredServers
                    )
                }

                // Otomatis cek server saat layar login terbuka agar logo & nama perusahaan web langsung tampil
                if (urlToAutoProbe.isNotBlank()) {
                    lastAutoProbedUrl = urlToAutoProbe
                    performServerProbe(
                        targetUrl = urlToAutoProbe,
                        silentOnError = !lockServerUrl
                    )
                }
            }
        }
    }

    fun onServerUrlChanged(newUrl: String) {
        if (lockServerUrl) return
        authRepository.clearMaintenanceState()
        _uiState.update {
            it.copy(
                serverUrl = newUrl,
                isServerVerified = false,
                serverStatusMessage = null,
                errorMessage = null,
                isServerInMaintenance = false,
                maintenanceForceLogout = false,
                maintenanceDate = "",
                companyPhone = ""
            )
        }
    }

    fun onRoleChanged(role: UserRole) {
        val effectiveRole = if (isCustomerOnly) UserRole.CUSTOMER else role
        _uiState.update { it.copy(selectedRole = effectiveRole, errorMessage = null) }
    }

    fun onUsernameChanged(username: String) {
        _uiState.update { it.copy(username = username, errorMessage = null) }
    }

    fun onPasswordChanged(password: String) {
        _uiState.update { it.copy(password = password, errorMessage = null) }
    }

    fun onTogglePasswordVisibility() {
        _uiState.update { it.copy(isPasswordVisible = !it.isPasswordVisible) }
    }

    fun onLanguageSelected(language: AppLanguage) {
        viewModelScope.launch {
            authRepository.setLanguage(language)
        }
    }

    fun onCheckServer() {
        val rawUrl = if (lockServerUrl) injectedServerUrl else _uiState.value.serverUrl
        if (rawUrl.isBlank()) return
        performServerProbe(targetUrl = rawUrl, silentOnError = false)
    }

    private fun performServerProbe(targetUrl: String, silentOnError: Boolean) {
        if (_uiState.value.isCheckingServer) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isCheckingServer = true,
                    serverStatusMessage = null,
                    errorMessage = if (silentOnError) it.errorMessage else null
                )
            }

            when (val res = authRepository.probeServer(targetUrl)) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isCheckingServer = false,
                            isServerVerified = true,
                            serverUrl = if (lockServerUrl) injectedServerUrl else res.data.serverUrl,
                            companyName = res.data.companyName,
                            currencyCode = res.data.currencyCode,
                            serverLogoUrl = res.data.logoUrl,
                            serverStatusMessage = res.message.ifBlank { res.data.companyName },
                            isServerInMaintenance = res.data.maintenanceMode,
                            maintenanceForceLogout = res.data.maintenanceForceLogout,
                            maintenanceDate = res.data.maintenanceDate,
                            companyPhone = res.data.companyPhone,
                            errorMessage = null
                        )
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        it.copy(
                            isCheckingServer = false,
                            isServerVerified = false,
                            isServerInMaintenance = false,
                            maintenanceForceLogout = false,
                            maintenanceDate = "",
                            errorMessage = if (silentOnError) it.errorMessage else res.message
                        )
                    }
                }
            }
        }
    }

    fun onSelectSavedServer(profile: ServerProfile) {
        if (isCustomerOnly && profile.role != UserRole.CUSTOMER) return
        val normalizedProfileUrl = DataStoreSessionStorage.normalizeServerUrl(profile.serverUrl)
        if (lockServerUrl && !normalizedProfileUrl.equals(injectedServerUrl, ignoreCase = true)) return

        viewModelScope.launch {
            authRepository.clearMaintenanceState()
            if (profile.token.isNotBlank()) {
                authRepository.switchSavedServer(profile.id)
            } else {
                val cleanUrl = if (lockServerUrl) injectedServerUrl else normalizedProfileUrl
                sessionStorage.updateServerPreview(
                    serverUrl = cleanUrl,
                    companyName = profile.companyName,
                    currencyCode = profile.currencyCode,
                    serverLogoUrl = profile.serverLogoUrl
                )
                _uiState.update {
                    it.copy(
                        serverUrl = cleanUrl,
                        companyName = profile.companyName.ifBlank { "PHPNuxBill" },
                        currencyCode = profile.currencyCode,
                        serverLogoUrl = profile.serverLogoUrl,
                        username = profile.username,
                        selectedRole = if (isCustomerOnly) UserRole.CUSTOMER else profile.role,
                        isServerVerified = true,
                        isServerInMaintenance = false,
                        maintenanceForceLogout = false,
                        maintenanceDate = "",
                        companyPhone = "",
                        errorMessage = null
                    )
                }
            }
        }
    }

    fun onRemoveSavedServer(profileId: String) {
        viewModelScope.launch {
            authRepository.removeSavedServer(profileId)
        }
    }

    fun onSubmitLogin() {
        val state = _uiState.value
        if (state.isSubmitting) return

        val effectiveUrl = if (lockServerUrl) injectedServerUrl else state.serverUrl
        val effectiveRole = if (isCustomerOnly) UserRole.CUSTOMER else state.selectedRole

        viewModelScope.launch {
            _uiState.update { it.copy(isSubmitting = true, errorMessage = null) }

            when (
                val res = authRepository.login(
                    serverUrl = effectiveUrl,
                    role = effectiveRole,
                    username = state.username,
                    password = state.password
                )
            ) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isSubmitting = false,
                            password = "",
                            companyName = res.data.companyName,
                            serverLogoUrl = res.data.logoUrl,
                            errorMessage = null
                        )
                    }
                }
                is ApiResult.Error -> {
                    if (res.isMaintenance) {
                        val maint = res.maintenance
                        _uiState.update {
                            it.copy(
                                isSubmitting = false,
                                errorMessage = null,
                                isServerInMaintenance = true,
                                maintenanceForceLogout = maint?.forceLogout ?: it.maintenanceForceLogout,
                                maintenanceDate = maint?.maintenanceDate.orEmpty().ifBlank { it.maintenanceDate },
                                companyPhone = maint?.companyPhone.orEmpty().ifBlank { it.companyPhone }
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                isSubmitting = false,
                                errorMessage = res.message
                            )
                        }
                    }
                }
            }
        }
    }

    fun onRecheckMaintenance(overrideServerUrl: String? = null) {
        if (_isRecheckingMaintenance.value) return
        val targetUrl = if (lockServerUrl) {
            injectedServerUrl
        } else {
            overrideServerUrl
                ?.takeIf { it.isNotBlank() }
                ?: maintenanceState.value?.serverUrl?.takeIf { it.isNotBlank() }
                ?: sessionState.value.activeServerUrl.takeIf { it.isNotBlank() }
                ?: _uiState.value.serverUrl
        }

        if (targetUrl.isBlank()) return

        viewModelScope.launch {
            _isRecheckingMaintenance.value = true
            try {
                when (val res = authRepository.probeServer(targetUrl)) {
                    is ApiResult.Success -> {
                        if (!res.data.maintenanceMode) {
                            authRepository.clearMaintenanceState()
                        }
                        _uiState.update {
                            it.copy(
                                isServerVerified = true,
                                serverUrl = if (lockServerUrl) injectedServerUrl else res.data.serverUrl,
                                companyName = res.data.companyName,
                                currencyCode = res.data.currencyCode,
                                serverLogoUrl = res.data.logoUrl,
                                isServerInMaintenance = res.data.maintenanceMode,
                                maintenanceForceLogout = res.data.maintenanceForceLogout,
                                maintenanceDate = res.data.maintenanceDate,
                                companyPhone = res.data.companyPhone
                            )
                        }
                    }
                    is ApiResult.Error -> Unit
                }
            } finally {
                _isRecheckingMaintenance.value = false
            }
        }
    }

    fun onDismissMaintenance() {
        authRepository.clearMaintenanceState()
    }

    fun onLogout() {
        viewModelScope.launch {
            authRepository.logout()
        }
    }

    class Factory(
        private val authRepository: AuthRepository,
        private val sessionStorage: SessionStorage
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AuthViewModel(
                authRepository = authRepository,
                sessionStorage = sessionStorage
            ) as T
        }
    }
}
