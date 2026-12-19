package com.emi.tuyeasie.ui

import android.app.Application
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.emi.tuyeasie.data.AppRelease
import com.emi.tuyeasie.data.AppUpdater
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface UpdatePhase {
    data object Available : UpdatePhase
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long?) : UpdatePhase
    data class ReadyToInstall(val apkFile: File, val permissionHint: Boolean = false) : UpdatePhase
    data class Failed(val message: String) : UpdatePhase
}

data class AppUpdateUiState(
    val release: AppRelease? = null,
    val phase: UpdatePhase = UpdatePhase.Available,
    val dismissed: Boolean = false,
    // Set once when a download finishes or the user taps Install; consumed by MainActivity.
    val pendingInstallApk: File? = null
)

class AppUpdateViewModel(
    application: Application,
    private val savedState: SavedStateHandle
) : AndroidViewModel(application) {
    private val updater = AppUpdater(application)
    private var downloadJob: Job? = null
    private val _uiState = MutableStateFlow(AppUpdateUiState())
    val uiState: StateFlow<AppUpdateUiState> = _uiState.asStateFlow()

    init {
        // RE-LSC: upstream Tuyeasie self-updates are intentionally disabled.
    }

    fun checkForUpdate() {
        return
        @Suppress("UNREACHABLE_CODE")
        viewModelScope.launch {
            val release = try {
                updater.checkLatestRelease()
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                // Startup check is optional by design: phone may be offline or on a device AP hotspot.
                Log.w(TAG, "Skipping update check: ${e.message}", e)
                return@launch
            }
            if (release != null) {
                val restoredApk = restoredApkFor(release)
                val restoredPhase = if (restoredApk != null) {
                    UpdatePhase.ReadyToInstall(
                        apkFile = restoredApk,
                        permissionHint = savedState.get<Boolean>(KEY_PERMISSION_DENIED) == true
                    )
                } else {
                    UpdatePhase.Available
                }
                _uiState.update { state ->
                    if (state.release?.version == release.version) state
                    else AppUpdateUiState(release = release, phase = restoredPhase, dismissed = false)
                }
            }
        }
    }

    fun startDownload() {
        val release = checkNotNull(_uiState.value.release) { "No update release available to download" }
        if (downloadJob?.isActive == true) return
        clearSavedApk()
        _uiState.update {
            it.copy(
                phase = UpdatePhase.Downloading(0L, release.apkSizeBytes),
                pendingInstallApk = null
            )
        }
        downloadJob = viewModelScope.launch {
            try {
                val apkFile = updater.downloadApk(release) { downloaded, total ->
                    _uiState.update { state ->
                        if (state.phase is UpdatePhase.Downloading) {
                            state.copy(phase = UpdatePhase.Downloading(downloaded, total))
                        } else state
                    }
                }
                savedState[KEY_PENDING_APK_NAME] = apkFile.name
                savedState[KEY_PENDING_VERSION] = release.version
                savedState[KEY_PERMISSION_DENIED] = false
                _uiState.update {
                    it.copy(
                        phase = UpdatePhase.ReadyToInstall(apkFile),
                        pendingInstallApk = apkFile
                    )
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                _uiState.update {
                    it.copy(phase = UpdatePhase.Failed(e.message ?: "Download failed"))
                }
            }
        }
    }

    fun triggerInstall() {
        val ready = _uiState.value.phase as UpdatePhase.ReadyToInstall
        if (!ready.apkFile.exists()) {
            startDownload()
            return
        }
        savedState[KEY_PERMISSION_DENIED] = false
        _uiState.update {
            it.copy(
                phase = ready.copy(permissionHint = false),
                pendingInstallApk = ready.apkFile
            )
        }
    }

    fun consumePendingInstall() {
        _uiState.update { it.copy(pendingInstallApk = null) }
    }

    /**
     * Handles return from `ACTION_MANAGE_UNKNOWN_APP_SOURCES`, including after process recreation on Android 11+.
     * Returns the APK to install immediately if permission is granted and the file still exists; otherwise updates
     * UI state (re-downloading if cache was evicted or showing the permission hint if denied) and returns null.
     */
    fun onInstallPermissionResult(granted: Boolean): File? {
        val state = _uiState.value
        val apk = when (val phase = state.phase) {
            is UpdatePhase.ReadyToInstall -> phase.apkFile
            else -> checkNotNull(savedState.get<String>(KEY_PENDING_APK_NAME)) {
                "Install permission result arrived without a pending APK"
            }.let(updater::cachedApk)
        }
        if (!apk.exists()) {
            clearSavedApk()
            if (state.release != null) startDownload()
            return null
        }
        if (granted) {
            savedState[KEY_PERMISSION_DENIED] = false
            if (state.phase is UpdatePhase.ReadyToInstall) {
                _uiState.update { it.copy(phase = (it.phase as UpdatePhase.ReadyToInstall).copy(permissionHint = false)) }
            }
            return apk
        }
        savedState[KEY_PERMISSION_DENIED] = true
        if (state.phase is UpdatePhase.ReadyToInstall) {
            _uiState.update { it.copy(phase = (it.phase as UpdatePhase.ReadyToInstall).copy(permissionHint = true)) }
        }
        return null
    }

    fun installIntent(apkFile: File): Intent = updater.installIntent(apkFile)

    fun dismiss() {
        downloadJob?.cancel()
        downloadJob = null
        clearSavedApk()
        _uiState.update { it.copy(dismissed = true, pendingInstallApk = null) }
    }

    private fun restoredApkFor(release: AppRelease): File? {
        if (savedState.get<String>(KEY_PENDING_VERSION) != release.version) return null
        val name = savedState.get<String>(KEY_PENDING_APK_NAME) ?: return null
        val file = updater.cachedApk(name)
        if (!file.exists()) return null
        if (release.apkSizeBytes != null && file.length() != release.apkSizeBytes) return null
        return file
    }

    private fun clearSavedApk() {
        savedState.remove<String>(KEY_PENDING_APK_NAME)
        savedState.remove<String>(KEY_PENDING_VERSION)
        savedState.remove<Boolean>(KEY_PERMISSION_DENIED)
    }

    private companion object {
        const val TAG = "AppUpdateViewModel"
        const val KEY_PENDING_APK_NAME = "pending_apk_name"
        const val KEY_PENDING_VERSION = "pending_apk_version"
        const val KEY_PERMISSION_DENIED = "install_permission_denied"
    }
}
