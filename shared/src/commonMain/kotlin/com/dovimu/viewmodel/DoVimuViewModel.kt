package com.dovimu.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dovimu.data.ApiException
import com.dovimu.data.DoVimuApi
import com.dovimu.data.DownloadItem
import com.dovimu.data.InspectResponse
import com.dovimu.data.MainTab
import com.dovimu.data.QualityKind
import com.dovimu.data.QualityOption
import com.dovimu.data.SearchResult
import com.dovimu.data.createHttpClient
import com.dovimu.data.canonicalizeMediaUrl
import com.dovimu.data.extractUrl
import com.dovimu.data.isDownloadablePage
import com.dovimu.data.isPlaylistUrl
import com.dovimu.data.isStaleBrowserUpdate
import com.dovimu.data.looksLikeUrl
import com.dovimu.data.preferredDownloadUrl
import com.dovimu.data.resolveAddress
import com.dovimu.data.sameMediaIdentity
import com.dovimu.data.sameMediaSite
import com.dovimu.data.videoIdentity
import com.dovimu.download.DownloadCoordinator
import com.dovimu.platform.PlatformServices
import com.dovimu.platform.WebNavAction
import com.dovimu.platform.toUserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UiState(
    val tab: MainTab = MainTab.Home,
    val url: String = "",
    val media: InspectResponse? = null,
    val inspecting: Boolean = false,
    val error: String? = null,
    val qualityKind: QualityKind = QualityKind.Video,
    val searchQuery: String = "",
    val searchResults: List<SearchResult> = emptyList(),
    val searching: Boolean = false,
    val jobs: List<DownloadItem> = emptyList(),
    val baseUrl: String = com.dovimu.platform.DEFAULT_API_URL,
    val apiOnline: Boolean? = null,
    val ffmpeg: Boolean = false,
    val apiVersion: String? = null,
    val settingsOpen: Boolean = false,
    val pinging: Boolean = false,
    val browserHome: Boolean = true,
    val browserInput: String = "",
    val browserCurrentUrl: String = "",
    val browserTitle: String = "",
    val browserProgress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val loadUrl: String = "",
    val loadId: Long = 0,
    val webNav: WebNavAction? = null,
    val qualitySheetOpen: Boolean = false,
    val choosingKind: Boolean = true,
    val extractId: Long = 0,
    val braveInstalled: Boolean = false,
    val requestedUrl: String = "",
    val inspectedUrl: String = "",
    val waitingForNavigation: Boolean = false,
)

class DoVimuViewModel(
    private val platform: PlatformServices,
) : ViewModel() {
    private val client = createHttpClient(platform.httpEngine)
    private val api = DoVimuApi(client) { _state.value.baseUrl }
    private val downloads = DownloadCoordinator.get(platform)
    private var inspectJob: Job? = null
    private var searchJob: Job? = null

    private val _state = MutableStateFlow(
        UiState(
            baseUrl = platform.settings.getBaseUrl(),
            braveInstalled = platform.hasBrave(),
            jobs = downloads.jobs.value,
        ),
    )
    val state: StateFlow<UiState> = _state

    private val errorHandler = CoroutineExceptionHandler { _, error ->
        _state.update { it.copy(error = error.toUserMessage(), pinging = false, inspecting = false, searching = false) }
    }

    private fun safeLaunch(block: suspend CoroutineScope.() -> Unit): Job =
        viewModelScope.launch(errorHandler, block = block)

    init {
        ping()
        viewModelScope.launch {
            downloads.jobs.collect { jobs ->
                _state.update { it.copy(jobs = jobs) }
            }
        }
        viewModelScope.launch {
            platform.observeIncomingDownloads().collect { url ->
                runCatching {
                    navigateTo(url)
                    inspect(url)
                }.onFailure { error ->
                    _state.update {
                        it.copy(inspecting = false, error = error.toUserMessage())
                    }
                }
            }
        }
    }

    fun selectTab(tab: MainTab) = _state.update { it.copy(tab = tab, error = null) }

    /** Updates a typed URL and drops stale inspect data when the site or video changes. */
    fun onUrlChange(value: String) {
        val previous = _state.value.url
        val next = if (looksLikeUrl(value)) canonicalizeMediaUrl(extractUrl(value)) else value
        val changed = looksLikeUrl(next) && looksLikeUrl(previous) &&
            (!sameMediaSite(previous, next) || (videoIdentity(previous) != null && !sameMediaIdentity(previous, next)))
        if (changed) {
            inspectJob?.cancel()
        }
        _state.update {
            it.copy(
                url = value,
                error = null,
                requestedUrl = if (looksLikeUrl(next)) next else it.requestedUrl,
                waitingForNavigation = if (changed) true else it.waitingForNavigation,
                media = if (changed) null else it.media,
                inspectedUrl = if (changed) "" else it.inspectedUrl,
                inspecting = if (changed) false else it.inspecting,
            )
        }
    }

    /** Loads a pasted link and uses it as the download target. */
    fun pasteUrl(raw: String) {
        navigateTo(extractUrl(raw))
    }

    /** Pins a typed or pasted address and loads it when it is a specific video URL. */
    fun onBrowserInput(value: String) {
        val extracted = extractUrl(value)
        val next = if (looksLikeUrl(extracted)) canonicalizeMediaUrl(extracted) else ""
        val previous = _state.value.requestedUrl.ifBlank { _state.value.url }
        val identityChanged = next.isNotBlank() && videoIdentity(next) != null && !sameMediaIdentity(previous, next)
        if (identityChanged) {
            navigateTo(next)
            return
        }
        val siteChanged = next.isNotBlank() && looksLikeUrl(previous) && !sameMediaSite(previous, next)
        if (siteChanged) {
            inspectJob?.cancel()
        }
        _state.update {
            it.copy(
                browserInput = value,
                error = null,
                url = if (next.isNotBlank()) next else it.url,
                requestedUrl = if (next.isNotBlank()) next else it.requestedUrl,
                waitingForNavigation = if (next.isNotBlank()) true else it.waitingForNavigation,
                browserCurrentUrl = if (next.isNotBlank()) next else it.browserCurrentUrl,
                media = if (siteChanged) null else it.media,
                inspectedUrl = if (siteChanged) "" else it.inspectedUrl,
                inspecting = if (siteChanged) false else it.inspecting,
            )
        }
    }

    fun submitAddress() {
        val typed = _state.value.browserInput.ifBlank { _state.value.browserCurrentUrl }
        navigateTo(typed)
    }

    /** Loads [raw] in the WebView and pins it so inspect/download send this URL. */
    fun navigateTo(raw: String) {
        val resolved = resolveAddress(raw)
        val url = if (looksLikeUrl(resolved)) canonicalizeMediaUrl(resolved) else resolved
        val previous = _state.value.requestedUrl.ifBlank { _state.value.url }
        val changed = looksLikeUrl(previous) && looksLikeUrl(url) &&
            (!sameMediaSite(previous, url) || (videoIdentity(previous) != null && !sameMediaIdentity(previous, url)))
        if (changed) {
            inspectJob?.cancel()
        }
        _state.update {
            it.copy(
                tab = MainTab.Home,
                browserHome = false,
                browserInput = url,
                browserCurrentUrl = url,
                loadUrl = url,
                loadId = it.loadId + 1,
                error = null,
                url = url,
                requestedUrl = url,
                waitingForNavigation = true,
                media = if (changed) null else it.media,
                inspectedUrl = if (changed) "" else it.inspectedUrl,
                inspecting = if (changed) false else it.inspecting,
            )
        }
    }

    fun goBrowserHome() = _state.update {
        it.copy(browserHome = true, browserTitle = "", browserProgress = 0)
    }

    fun browserBack() {
        val state = _state.value
        if (!state.browserHome && state.canGoBack) {
            _state.update {
                it.copy(
                    webNav = WebNavAction.Back,
                    waitingForNavigation = false,
                )
            }
            return
        }
        if (!state.browserHome) goBrowserHome()
    }

    fun browserForward() = _state.update {
        it.copy(webNav = WebNavAction.Forward, waitingForNavigation = false)
    }

    fun reloadPage() = _state.update { it.copy(webNav = WebNavAction.Reload) }

    fun onWebNavHandled() = _state.update { it.copy(webNav = null) }

    /** Follows the WebView URL, and ignores leftovers from the previous site. */
    fun onBrowserUrlChange(url: String, updateInput: Boolean = true) {
        val clean = canonicalizeMediaUrl(url).ifBlank { url }
        val current = _state.value
        val requested = current.requestedUrl.ifBlank { current.url }
        if (isStaleBrowserUpdate(requested, clean, current.waitingForNavigation)) return
        if (current.qualitySheetOpen && current.inspectedUrl.isNotBlank() &&
            looksLikeUrl(clean) && videoIdentity(current.inspectedUrl) != null &&
            !sameMediaSite(current.inspectedUrl, clean)
        ) {
            return
        }
        if (clean == current.browserCurrentUrl && clean == current.url && !current.waitingForNavigation) return

        val previous = current.url.ifBlank { current.browserCurrentUrl }
        val identityChanged = videoIdentity(previous) != null && videoIdentity(clean) != null &&
            !sameMediaIdentity(previous, clean)
        val siteChanged = looksLikeUrl(previous) && looksLikeUrl(clean) && !sameMediaSite(previous, clean)
        if ((identityChanged || siteChanged) && !current.qualitySheetOpen) {
            inspectJob?.cancel()
        }

        val landed = sameMediaIdentity(requested, clean) ||
            (videoIdentity(requested) == null && sameMediaSite(requested, clean))
        val stillWaiting = current.waitingForNavigation && !landed
        val shownUrl = when {
            stillWaiting && looksLikeUrl(requested) && !sameMediaSite(requested, clean) -> requested
            else -> clean
        }

        _state.update {
            it.copy(
                browserCurrentUrl = shownUrl,
                browserInput = if (updateInput) shownUrl else it.browserInput,
                url = if (stillWaiting) it.url else clean,
                requestedUrl = if (stillWaiting) requested else clean,
                waitingForNavigation = stillWaiting,
                media = if ((identityChanged || siteChanged) && !it.qualitySheetOpen) null else it.media,
                inspectedUrl = if ((identityChanged || siteChanged) && !it.qualitySheetOpen) "" else it.inspectedUrl,
                inspecting = if ((identityChanged || siteChanged) && !it.qualitySheetOpen) false else it.inspecting,
            )
        }
    }

    fun onBrowserTitle(title: String) = _state.update { it.copy(browserTitle = title) }

    fun onBrowserProgress(progress: Int) = _state.update { it.copy(browserProgress = progress) }

    fun onCanGoBack(value: Boolean) = _state.update { it.copy(canGoBack = value) }

    fun onCanGoForward(value: Boolean) = _state.update { it.copy(canGoForward = value) }

    /** Inspects the pinned or current link. Does not extract JS from a stale page. */
    fun downloadCurrentPage() {
        val state = _state.value
        val target = currentDownloadUrl()
        if (!looksLikeUrl(target) && (state.browserHome || state.loadId == 0L)) {
            _state.update {
                it.copy(error = "Abre un video o pega un enlace para descargar.")
            }
            return
        }
        val hasConcreteMedia = looksLikeUrl(target) &&
            (isDownloadablePage(target) || videoIdentity(target) != null)
        _state.update {
            it.copy(
                extractId = if (hasConcreteMedia) it.extractId else it.extractId + 1,
                qualitySheetOpen = true,
                inspecting = true,
                media = null,
                choosingKind = true,
                error = null,
                url = if (looksLikeUrl(target)) target else it.url,
            )
        }
        if (hasConcreteMedia) {
            inspect(target)
        }
    }

    /** Inspects a JS-extracted URL only when it matches the pinned site. */
    fun onExtractedUrl(url: String) {
        val current = _state.value
        val target = canonicalizeMediaUrl(url.ifBlank { current.browserCurrentUrl })
        val requested = current.requestedUrl.ifBlank { current.url }
        if (isStaleBrowserUpdate(requested, target, current.waitingForNavigation)) return
        if (looksLikeUrl(requested) && videoIdentity(requested) != null &&
            looksLikeUrl(target) && !sameMediaSite(requested, target)
        ) {
            return
        }
        if (current.inspectedUrl.isNotBlank() && videoIdentity(current.inspectedUrl) != null &&
            looksLikeUrl(target) && !sameMediaSite(current.inspectedUrl, target)
        ) {
            return
        }
        if (!looksLikeUrl(target)) {
            _state.update {
                it.copy(
                    inspecting = false,
                    error = "No se detectó un video en reproducción. Abre un video y pulsa Descargar.",
                )
            }
            return
        }
        inspect(target)
    }

    fun closeQualitySheet() = _state.update {
        it.copy(qualitySheetOpen = false, choosingKind = true)
    }

    fun backDownloadStep() {
        val state = _state.value
        if (!state.choosingKind) {
            _state.update { it.copy(choosingKind = true) }
        } else {
            closeQualitySheet()
        }
    }

    fun openInBrave() {
        val url = _state.value.browserCurrentUrl.ifBlank { resolveAddress("youtube") }
        val opened = runCatching { platform.openInBrave(url) }.getOrElse { error ->
            _state.update { it.copy(error = error.toUserMessage()) }
            return
        }
        if (!opened) {
            _state.update { it.copy(error = "Brave no está instalado. Se abrió la Play Store.") }
        }
    }

    fun onSearchQueryChange(value: String) = _state.update { it.copy(searchQuery = value) }

    fun openSettings(open: Boolean) = _state.update { it.copy(settingsOpen = open) }

    fun onBaseUrlChange(value: String) = _state.update { it.copy(baseUrl = value.trim()) }

    fun saveBaseUrl() {
        val url = _state.value.baseUrl.trim().trimEnd('/')
        val normalized = if (url.startsWith("http")) url else "http://$url"
        platform.settings.setBaseUrl(normalized)
        _state.update { it.copy(baseUrl = normalized) }
        ping()
    }

    fun useEmulatorUrl() {
        _state.update { it.copy(baseUrl = com.dovimu.platform.DEFAULT_API_URL) }
        saveBaseUrl()
    }

    fun ping() {
        safeLaunch {
            _state.update { it.copy(pinging = true) }
            try {
                val health = api.health()
                _state.update {
                    it.copy(
                        pinging = false,
                        apiOnline = health.status == "ok",
                        ffmpeg = health.ffmpeg,
                        apiVersion = health.version,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update {
                    it.copy(pinging = false, apiOnline = false, ffmpeg = false)
                }
            }
        }
    }

    /** Sends the current target URL to POST /media/inspect. */
    fun inspect(fromUrl: String? = null) {
        val raw = fromUrl ?: currentDownloadUrl()
        val url = canonicalizeMediaUrl(raw)
        if (!looksLikeUrl(url)) {
            _state.update { it.copy(error = "Pega un enlace http o https válido.") }
            return
        }
        inspectJob?.cancel()
        inspectJob = safeLaunch {
            _state.update {
                it.copy(
                    url = url,
                    requestedUrl = if (it.waitingForNavigation && it.requestedUrl.isNotBlank()) it.requestedUrl else url,
                    inspectedUrl = url,
                    inspecting = true,
                    error = null,
                    media = null,
                    qualitySheetOpen = true,
                    choosingKind = true,
                )
            }
            try {
                val result = api.inspect(url, playlist = isPlaylistUrl(url))
                val resultUrl = canonicalizeMediaUrl(result.webpageUrl)
                val keepUrl = if (looksLikeUrl(resultUrl) &&
                    (sameMediaSite(url, resultUrl) || sameMediaIdentity(url, resultUrl))
                ) {
                    resultUrl
                } else {
                    url
                }
                _state.update {
                    it.copy(
                        inspecting = false,
                        media = result,
                        inspectedUrl = keepUrl,
                        choosingKind = true,
                        ffmpeg = result.ffmpegAvailable || it.ffmpeg,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                _state.update { it.copy(inspecting = false, error = e.message) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        inspecting = false,
                        error = e.toUserMessage().ifBlank { "No se pudo conectar con la API. Revisa la URL en ajustes." },
                    )
                }
            }
        }
    }

    fun inspectEntry(url: String?) {
        if (url.isNullOrBlank()) return
        inspect(url)
    }

    fun selectQualityKind(kind: QualityKind) = _state.update {
        it.copy(qualityKind = kind, choosingKind = false)
    }

    /** Starts a download with the inspected URL, not a leftover webpage_url. */
    fun download(quality: QualityOption) {
        val media = _state.value.media
        if (media == null) {
            _state.update { it.copy(error = "Todavía no hay un video para descargar.") }
            return
        }
        val url = downloadUrlFor(media)
        if (!looksLikeUrl(url)) {
            _state.update { it.copy(error = "No hay un enlace válido para descargar.") }
            return
        }
        safeLaunch {
            try {
                downloads.start(url, quality, media)
                _state.update {
                    it.copy(
                        tab = MainTab.Downloads,
                        qualitySheetOpen = false,
                        choosingKind = true,
                        error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                _state.update { it.copy(error = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(error = e.toUserMessage().ifBlank { "No se pudo iniciar la descarga." }) }
            }
        }
    }

    fun search() {
        val query = _state.value.searchQuery.trim()
        if (query.isEmpty()) return
        searchJob?.cancel()
        searchJob = safeLaunch {
            _state.update { it.copy(searching = true, error = null) }
            try {
                val result = api.search(query)
                _state.update {
                    it.copy(searching = false, searchResults = result.results)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                _state.update { it.copy(searching = false, error = e.message) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        searching = false,
                        error = e.toUserMessage().ifBlank { "No se pudo buscar. ¿Está encendida la API?" },
                    )
                }
            }
        }
    }

    fun openSearchResult(result: SearchResult) {
        val url = result.url ?: return
        _state.update { it.copy(searchQuery = result.title, tab = MainTab.Home) }
        navigateTo(url)
        inspect(url)
    }

    fun openLocalFile(item: DownloadItem) {
        val uri = item.localUri ?: return
        val failure = runCatching { platform.openFile(uri, item.mime) }
            .getOrElse { it.toUserMessage() }
        if (!failure.isNullOrBlank()) {
            _state.update { it.copy(error = failure) }
        }
    }

    fun retrySave(item: DownloadItem) {
        downloads.retrySave(item)
    }

    fun cancelJob(item: DownloadItem) {
        downloads.cancel(item)
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    /** URL the user asked to download, ignoring a stale WebView page. */
    private fun currentDownloadUrl(): String {
        val state = _state.value
        return preferredDownloadUrl(
            requestedUrl = state.requestedUrl,
            browserCurrentUrl = state.browserCurrentUrl,
            inspectedUrl = state.inspectedUrl,
            typedUrl = state.url.ifBlank { state.browserInput },
            waitingForNavigation = state.waitingForNavigation,
        )
    }

    /** URL sent to POST /media/download; keeps the inspected link if the page URL changed site. */
    private fun downloadUrlFor(media: InspectResponse): String {
        val state = _state.value
        val inspected = canonicalizeMediaUrl(state.inspectedUrl)
        if (looksLikeUrl(inspected)) return inspected
        val preferred = currentDownloadUrl()
        if (looksLikeUrl(preferred)) return preferred
        val page = canonicalizeMediaUrl(media.webpageUrl)
        if (looksLikeUrl(page) && (preferred.isBlank() || sameMediaSite(preferred, page))) {
            return page
        }
        return canonicalizeMediaUrl(
            state.url.ifBlank { state.browserCurrentUrl }.ifBlank { page },
        )
    }

    override fun onCleared() {
        client.close()
        super.onCleared()
    }
}
