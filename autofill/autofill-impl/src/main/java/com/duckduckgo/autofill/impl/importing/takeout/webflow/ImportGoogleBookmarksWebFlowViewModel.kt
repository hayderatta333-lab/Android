/*
 * Copyright (c) 2025 DuckDuckGo
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.duckduckgo.autofill.impl.importing.takeout.webflow

import android.os.Parcelable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.duckduckgo.anvil.annotations.ContributesViewModel
import com.duckduckgo.autofill.api.AutofillFeature
import com.duckduckgo.autofill.api.domain.app.LoginCredentials
import com.duckduckgo.autofill.api.domain.app.LoginTriggerType
import com.duckduckgo.autofill.impl.importing.takeout.feature.BookmarkImportConfigStore
import com.duckduckgo.autofill.impl.importing.takeout.processor.TakeoutBookmarkImporter
import com.duckduckgo.autofill.impl.importing.takeout.zip.TakeoutBookmarkExtractor
import com.duckduckgo.autofill.impl.importing.takeout.zip.TakeoutBookmarkExtractor.ExtractionResult
import com.duckduckgo.autofill.impl.importing.takeout.zip.TakeoutZipDownloader
import com.duckduckgo.autofill.impl.store.ReAuthenticationDetails
import com.duckduckgo.autofill.impl.store.ReauthenticationHandler
import com.duckduckgo.common.utils.DispatcherProvider
import com.duckduckgo.di.scopes.FragmentScope
import com.duckduckgo.savedsites.api.service.ImportSavedSitesResult
import com.duckduckgo.savedsites.api.service.SavedSitesImporter.ImportFolder
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import logcat.LogPriority.WARN
import logcat.logcat

@ContributesViewModel(FragmentScope::class)
class ImportGoogleBookmarksWebFlowViewModel @Inject constructor(
    private val dispatchers: DispatcherProvider,
    private val reauthenticationHandler: ReauthenticationHandler,
    private val autofillFeature: AutofillFeature,
    private val bookmarkExtractor: TakeoutBookmarkExtractor,
    private val takeoutBookmarkImporter: TakeoutBookmarkImporter,
    private val takeoutZipDownloader: TakeoutZipDownloader,
    private val bookmarkImportConfigStore: BookmarkImportConfigStore,
) : ViewModel() {

    private val _viewState = MutableStateFlow<ViewState>(ViewState.Initializing)
    val viewState: StateFlow<ViewState> = _viewState

    private val _commands = MutableSharedFlow<Command>(replay = 0, extraBufferCapacity = 1)
    val commands: SharedFlow<Command> = _commands

    suspend fun loadInitialWebpage() {
        withContext(dispatchers.io()) {
            val initialUrl = bookmarkImportConfigStore.getConfig().launchUrlGoogleTakeout
            _viewState.value = ViewState.LoadingWebPage(initialUrl)
        }
    }

    fun onDownloadDetected(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String,
        contentLength: Long,
        currentUrl: String?,
    ) {
        viewModelScope.launch(dispatchers.io()) {
            logcat { "Download detected: $url, mimeType: $mimeType, contentDisposition: $contentDisposition" }

            // Check if this looks like a valid Google Takeout bookmark export
            val isValidImport = when {
                mimeType == "application/zip" || mimeType == "application/octet-stream" ||
                    url.contains(".zip") ||
                    url.contains("takeout.google.com") ||
                    contentDisposition?.contains("attachment") == true -> true
                else -> false
            }

            if (isValidImport) {
                logcat { "Valid bookmark import detected, starting download... $url" }
                handleBookmarkZipDownload(url, userAgent)
            } else {
                logcat { "Invalid import type detected, exiting as failure. URL: $url" }
                _commands.emit(Command.ExitFlowAsFailure(UserCannotImportReason.DownloadError))
            }
        }
    }

    private suspend fun handleBookmarkZipDownload(
        url: String,
        userAgent: String,
    ) {
        try {
            val zipData = takeoutZipDownloader.downloadZip(url, userAgent)
            _commands.emit(Command.ProcessDownloadedZipData(zipData))
        } catch (e: Exception) {
            logcat(WARN) { "Bookmark zip download failed: ${e.message}" }
            _commands.emit(Command.ExitFlowAsFailure(UserCannotImportReason.DownloadError))
        }
    }

    fun onBookmarkZipAvailable(zipData: ByteArray, folderName: String) {
        viewModelScope.launch(dispatchers.io()) {
            try {
                val extractionResult = bookmarkExtractor.extractBookmarksHtml(zipData)
                onBookmarksExtracted(extractionResult, folderName)
            } catch (e: Exception) {
                logcat(WARN) { "Error processing bookmark zip: ${e.message}" }
                _commands.emit(Command.ExitFlowAsFailure(UserCannotImportReason.ErrorParsingBookmarks))
            }
        }
    }

    private suspend fun onBookmarksExtracted(extractionResult: ExtractionResult, folderName: String) {
        when (extractionResult) {
            is ExtractionResult.Success -> {
                val importResult = takeoutBookmarkImporter.importBookmarks(
                    htmlContent = extractionResult.bookmarkHtmlContent,
                    destination = ImportFolder.Folder(folderName),
                )
                onBookmarksImported(importResult, folderName)
            }

            is ExtractionResult.Error -> {
                logcat(WARN) { "Error extracting bookmarks from zip" }
                _commands.emit(Command.ExitFlowAsFailure(UserCannotImportReason.ErrorParsingBookmarks))
            }
        }
    }

    private suspend fun onBookmarksImported(importResult: ImportSavedSitesResult, folderName: String) {
        when (importResult) {
            is ImportSavedSitesResult.Success -> {
                val importedCount = importResult.savedSites.size
                logcat { "Successfully imported $importedCount bookmarks into '$folderName' folder" }
                _commands.emit(Command.ExitFlowWithSuccess(importedCount))
            }

            is ImportSavedSitesResult.Error -> {
                logcat(WARN) { "Error importing bookmarks: ${importResult.exception.message}" }
                _commands.emit(Command.ExitFlowAsFailure(UserCannotImportReason.ErrorParsingBookmarks))
            }
        }
    }

    fun onCloseButtonPressed(url: String?) {
        terminateFlowAsCancellation(url ?: "unknown")
    }

    fun onBackButtonPressed(
        url: String? = null,
        canGoBack: Boolean = false,
    ) {
        // if WebView can't go back, then we're at the first stage or something's gone wrong. Either way, time to cancel out of the screen.
        if (!canGoBack) {
            terminateFlowAsCancellation(url ?: "unknown")
            return
        }

        _viewState.value = ViewState.NavigatingBack
    }

    private fun terminateFlowAsCancellation(url: String) {
        viewModelScope.launch {
            _viewState.value = ViewState.UserCancelledImportFlow(stage = "unknown")
        }
    }

    fun firstPageLoading() {
        _viewState.value = ViewState.ShowWebPage
    }

    suspend fun getReauthData(originalUrl: String): ReAuthenticationDetails? {
        return withContext(dispatchers.io()) {
            if (canReAuthenticate()) {
                reauthenticationHandler.retrieveReauthData(originalUrl)
            } else {
                null
            }
        }
    }

    private suspend fun canReAuthenticate(): Boolean {
        return withContext(dispatchers.io()) {
            autofillFeature.canReAuthenticateGoogleLoginsAutomatically().isEnabled()
        }
    }

    fun onStoredCredentialsAvailable(
        originalUrl: String,
        credentials: List<LoginCredentials>,
        triggerType: LoginTriggerType,
        scenarioAllowsReAuthentication: Boolean,
    ) {
        viewModelScope.launch {
            logcat { "Bookmark import - onStoredCredentialsAvailable. re-AuthAllowed=$scenarioAllowsReAuthentication, triggerType=$triggerType" }
            val reauthData = if (scenarioAllowsReAuthentication) getReauthData(originalUrl) else null
            if (reauthData?.password != null) {
                logcat { "Stored credentials available but using re-authentication details instead: $reauthData" }
                _commands.emit(
                    Command.InjectCredentialsFromReauth(
                        url = originalUrl,
                        password = reauthData.password,
                    ),
                )
            } else {
                logcat { "No re-auth data available or permitted, prompting user to select stored credentials" }
                _commands.emit(
                    Command.PromptUserToSelectFromStoredCredentials(
                        originalUrl = originalUrl,
                        credentials = credentials,
                        triggerType = triggerType,
                    ),
                )
            }
        }
    }

    fun onNoStoredCredentialsAvailable(originalUrl: String) {
        viewModelScope.launch {
            logcat { "Bookmark import - onNoStoredCredentialsAvailable for $originalUrl" }
            _commands.emit(Command.NoCredentialsAvailable)
        }
    }

    fun onCredentialsAutofilled(originalUrl: String, password: String?) {
        logcat { "Bookmark import - credentials autofilled for $originalUrl" }
        reauthenticationHandler.storeForReauthentication(originalUrl, password)
    }

    fun onCredentialsAvailableToSave(currentUrl: String, credentials: LoginCredentials) {
        logcat { "Bookmark import - credentials available to save for $currentUrl" }
        // Store credentials for potential re-use during this flow
        reauthenticationHandler.storeForReauthentication(currentUrl, credentials.password)
    }

    sealed interface Command {
        data class InjectCredentialsFromReauth(val url: String? = null, val username: String = "", val password: String?) : Command
        data class PromptUserToSelectFromStoredCredentials(
            val originalUrl: String,
            val credentials: List<LoginCredentials>,
            val triggerType: LoginTriggerType,
        ) : Command
        data object NoCredentialsAvailable : Command
        data class ExitFlowWithSuccess(val importedCount: Int) : Command
        data class ExitFlowAsFailure(val reason: UserCannotImportReason) : Command
        data class ProcessDownloadedZipData(val zipData: ByteArray) : Command {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false
                return zipData.contentEquals((other as ProcessDownloadedZipData).zipData)
            }

            override fun hashCode(): Int {
                return zipData.contentHashCode()
            }
        }
    }

    sealed interface ViewState {
        data object Initializing : ViewState
        data object ShowWebPage : ViewState
        data class LoadingWebPage(val url: String) : ViewState
        data class UserCancelledImportFlow(val stage: String) : ViewState
        data class UserFinishedCannotImport(val reason: UserCannotImportReason) : ViewState
        data object NavigatingBack : ViewState
        data class ShowError(val reason: UserCannotImportReason) : ViewState
    }

    sealed interface UserCannotImportReason : Parcelable {
        @Parcelize
        data object ErrorParsingBookmarks : UserCannotImportReason

        @Parcelize
        data object NetworkError : UserCannotImportReason

        @Parcelize
        data object DownloadError : UserCannotImportReason
    }

    sealed interface BackButtonAction {
        data object NavigateBack : BackButtonAction
    }
}
