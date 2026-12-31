package io.github.beingnoability.aegisbox.ui

import io.github.beingnoability.aegisbox.core.AppUpdateChecker
import io.github.beingnoability.aegisbox.core.UpdateCheckResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface AppUpdateUiState {
    data object Idle : AppUpdateUiState
    data object Checking : AppUpdateUiState
    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
    ) : AppUpdateUiState
    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releaseUrl: String,
    ) : AppUpdateUiState
    data class Error(
        val message: String,
    ) : AppUpdateUiState
}

/**
 * Pure in-memory controller for manual zero-telemetry update checks.
 *
 * Holds zero disk persistence and performs zero automatic requests on initialization;
 * checks run exclusively when the user explicitly triggers [checkForUpdates].
 */
class AppUpdateController(
    private val scope: CoroutineScope,
    private val checker: AppUpdateChecker = AppUpdateChecker(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow<AppUpdateUiState>(AppUpdateUiState.Idle)
    val state: StateFlow<AppUpdateUiState> = _state.asStateFlow()

    fun checkForUpdates() {
        while (true) {
            val current = _state.value
            if (current is AppUpdateUiState.Checking) return
            if (_state.compareAndSet(current, AppUpdateUiState.Checking)) break
        }

        scope.launch {
            val result = try {
                withContext(ioDispatcher) {
                    checker.checkForUpdate()
                }
            } catch (e: CancellationException) {
                _state.compareAndSet(AppUpdateUiState.Checking, AppUpdateUiState.Idle)
                throw e
            } catch (e: Exception) {
                val msg = e.message?.trim().orEmpty().take(120).ifEmpty { "Unexpected error" }
                UpdateCheckResult.Error(msg)
            }

            _state.value = when (result) {
                is UpdateCheckResult.UpToDate -> AppUpdateUiState.UpToDate(
                    currentVersion = result.currentVersion,
                    latestVersion = result.latestVersion,
                )
                is UpdateCheckResult.UpdateAvailable -> AppUpdateUiState.UpdateAvailable(
                    currentVersion = result.currentVersion,
                    latestVersion = result.latestVersion,
                    releaseUrl = result.releaseUrl,
                )
                is UpdateCheckResult.Error -> AppUpdateUiState.Error(
                    message = result.message,
                )
            }
        }
    }
}
