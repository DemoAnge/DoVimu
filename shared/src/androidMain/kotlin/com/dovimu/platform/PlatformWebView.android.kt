package com.dovimu.platform

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.toColorInt
import com.dovimu.data.canonicalizeMediaUrl
import com.dovimu.data.isBrowsableUrl
import com.dovimu.shared.R
import org.json.JSONTokener

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun PlatformWebView(
    loadUrl: String,
    loadId: Long,
    navigation: WebNavAction?,
    onNavigationHandled: () -> Unit,
    onUrlChange: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onProgress: (Int) -> Unit,
    onCanGoBack: (Boolean) -> Unit,
    onCanGoForward: (Boolean) -> Unit,
    canGoBack: Boolean,
    extractId: Long,
    onExtractedUrl: (String) -> Unit,
    active: Boolean,
    modifier: Modifier,
) {
    val mainHandler = Handler(Looper.getMainLooper())
    BrowserCallbacks.onUrlChange = { raw ->
        val url = canonicalizeMediaUrl(raw)
        if (isBrowsableUrl(url) || isBrowsableUrl(raw)) {
            onUrlChange(if (isBrowsableUrl(url)) url else raw)
        }
    }
    BrowserCallbacks.onTitleChange = onTitleChange
    BrowserCallbacks.onProgress = onProgress
    BrowserCallbacks.onCanGoBack = onCanGoBack
    BrowserCallbacks.onCanGoForward = onCanGoForward
    BrowserCallbacks.onExtractedUrl = onExtractedUrl
    BrowserCallbacks.onNavigationHandled = onNavigationHandled

    AndroidView(
        modifier = modifier,
        factory = { context ->
            try {
                PersistentWebView.obtain(context).also { web ->
                    bindIfNeeded(web, mainHandler)
                }
            } catch (error: Throwable) {
                CrashReporter.recordNonFatal(error)
                TextView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    gravity = Gravity.CENTER
                    setPadding(48, 48, 48, 48)
                    setTextColor("#F5F5F7".toColorInt())
                    text = context.getString(R.string.browser_start_failed, error.toUserMessage())
                }
            }
        },
        update = { view ->
            if (view !is WebView) return@AndroidView
            PersistentWebView.run {
                if (PersistentWebView.lastLoadId != loadId && loadUrl.isNotBlank()) {
                    PersistentWebView.lastLoadId = loadId
                    loadUrl(loadUrl)
                }
                when (navigation) {
                    WebNavAction.Back -> if (canGoBack()) goBack()
                    WebNavAction.Forward -> if (canGoForward()) goForward()
                    WebNavAction.Reload -> reload()
                    null -> Unit
                }
                if (navigation != null) {
                    runCatching { BrowserCallbacks.onNavigationHandled() }
                        .onFailure(CrashReporter::recordNonFatal)
                }
                if (extractId > 0 && PersistentWebView.lastExtractId != extractId) {
                    PersistentWebView.lastExtractId = extractId
                    val fallback = url.orEmpty()
                    evaluateJavascript(EXTRACT_VIDEO_JS) { raw ->
                        runCatching {
                            val extracted = parseJsString(raw) ?: fallback
                            BrowserCallbacks.onExtractedUrl(
                                canonicalizeMediaUrl(extracted).ifBlank { extracted }.ifBlank { fallback },
                            )
                        }.onFailure { error ->
                            CrashReporter.recordNonFatal(error)
                            runCatching { BrowserCallbacks.onExtractedUrl(fallback) }
                        }
                    }
                }
                if (PersistentWebView.lastActive != active) {
                    PersistentWebView.lastActive = active
                    if (active) {
                        onResume()
                        url?.takeIf { isBrowsableUrl(it) }?.let {
                            runCatching { BrowserCallbacks.onUrlChange(it) }
                        }
                        runCatching { BrowserCallbacks.onCanGoBack(canGoBack()) }
                        runCatching { BrowserCallbacks.onCanGoForward(canGoForward()) }
                        evaluateJavascript(PLAYER_HOOK_JS, null)
                    } else {
                        onPause()
                    }
                }
            }
        },
        onRelease = {
            // Keep the WebView instance so Descargas/Buscar do not wipe navigation.
        },
    )

    BackHandler(enabled = active && canGoBack) {
        PersistentWebView.run { if (canGoBack()) goBack() }
    }
}

private object BrowserCallbacks {
    var onUrlChange: (String) -> Unit = {}
    var onTitleChange: (String) -> Unit = {}
    var onProgress: (Int) -> Unit = {}
    var onCanGoBack: (Boolean) -> Unit = {}
    var onCanGoForward: (Boolean) -> Unit = {}
    var onExtractedUrl: (String) -> Unit = {}
    var onNavigationHandled: () -> Unit = {}
}

private fun bindIfNeeded(web: WebView, mainHandler: Handler) {
    if (PersistentWebView.clientsBound) return
    PersistentWebView.clientsBound = true
    runCatching { bindClients(web, mainHandler) }
        .onFailure { error ->
            PersistentWebView.clientsBound = false
            CrashReporter.recordNonFatal(error)
        }
}

private fun bindClients(web: WebView, mainHandler: Handler) {
    web.addJavascriptInterface(
        DovimuJsBridge(mainHandler) { url ->
            runCatching { BrowserCallbacks.onUrlChange(url) }.onFailure(CrashReporter::recordNonFatal)
        },
        "Dovimu",
    )
    web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val scheme = request.url?.scheme?.lowercase()
            return !(scheme == "http" || scheme == "https")
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            runCatching {
                url?.let(BrowserCallbacks.onUrlChange)
                BrowserCallbacks.onCanGoBack(view.canGoBack())
                BrowserCallbacks.onCanGoForward(view.canGoForward())
            }.onFailure(CrashReporter::recordNonFatal)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            runCatching {
                url?.let(BrowserCallbacks.onUrlChange)
                view.title?.let(BrowserCallbacks.onTitleChange)
                BrowserCallbacks.onCanGoBack(view.canGoBack())
                BrowserCallbacks.onCanGoForward(view.canGoForward())
                view.evaluateJavascript(PLAYER_HOOK_JS, null)
            }.onFailure(CrashReporter::recordNonFatal)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            runCatching {
                url?.let(BrowserCallbacks.onUrlChange)
                BrowserCallbacks.onCanGoBack(view.canGoBack())
                BrowserCallbacks.onCanGoForward(view.canGoForward())
                view.evaluateJavascript(PLAYER_HOOK_JS, null)
            }.onFailure(CrashReporter::recordNonFatal)
        }
    }
    web.webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            runCatching { BrowserCallbacks.onProgress(newProgress) }
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            runCatching { title?.let(BrowserCallbacks.onTitleChange) }
        }
    }
}

private class DovimuJsBridge(
    private val handler: Handler,
    private val onVideo: (String) -> Unit,
) {
    @JavascriptInterface
    fun videoUrl(url: String) {
        if (url.isBlank() || url.length > 2000) return
        handler.post {
            runCatching { onVideo(url) }.onFailure(CrashReporter::recordNonFatal)
        }
    }
}

private fun parseJsString(raw: String?): String? {
    if (raw.isNullOrBlank() || raw == "null") return null
    return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
        ?: raw.trim('"').replace("\\/", "/")
}

private const val EXTRACT_VIDEO_JS = """
(function(){
  function isYoutubeHost() {
    var host = (location.hostname || '').toLowerCase();
    return /(^|\.)youtube\.com$|(^|\.)youtube-nocookie\.com$|(^|\.)youtu\.be$/.test(host);
  }
  function youtubeId() {
    if (!isYoutubeHost()) return null;
    try {
      var v = new URLSearchParams(location.search).get('v');
      if (v && v.length >= 11) return v.substring(0, 11);
    } catch (e) {}
    var path = location.pathname || '';
    var m = path.match(/\/(shorts|embed|live|v)\/([a-zA-Z0-9_-]{6,})/);
    if (m) return m[2];
    try {
      var host = location.hostname || '';
      if (/youtu\.be$/.test(host)) {
        var id = (location.pathname || '').replace(/^\//,'').split('/')[0];
        if (id && id.length >= 11) return id.substring(0, 11);
      }
    } catch (e) {}
    try {
      var player = document.querySelector('video');
      if (player) {
        var el = document.querySelector('[video-id], [videoid], ytd-watch-flexy, ytm-player-microformat-renderer');
        if (el) {
          var attr = el.getAttribute('video-id') || el.getAttribute('videoid');
          if (attr && attr.length >= 11) return attr.substring(0, 11);
        }
      }
    } catch (e) {}
    return null;
  }
  var id = youtubeId();
  if (id) return 'https://www.youtube.com/watch?v=' + id;
  try {
    if (/tiktok\.com/.test(location.host) && /\/video\//.test(location.pathname))
      return location.origin + location.pathname;
  } catch (e) {}
  return location.href;
})();
"""

private const val PLAYER_HOOK_JS = """
(function(){
  function isYoutubeHost() {
    var host = (location.hostname || '').toLowerCase();
    return /(^|\.)youtube\.com$|(^|\.)youtube-nocookie\.com$|(^|\.)youtu\.be$/.test(host);
  }
  function youtubeIdFromLocation() {
    if (!isYoutubeHost()) return null;
    try {
      var v = new URLSearchParams(location.search).get('v');
      if (v && v.length >= 11) return v.substring(0, 11);
    } catch (e) {}
    var path = location.pathname || '';
    var m = path.match(/\/(shorts|embed|live|v)\/([a-zA-Z0-9_-]{6,})/);
    if (m) return m[2];
    try {
      var host = location.hostname || '';
      if (/youtu\.be$/.test(host)) {
        var id = path.replace(/^\//,'').split('/')[0];
        if (id && id.length >= 11) return id.substring(0, 11);
      }
    } catch (e) {}
    return null;
  }
  function currentUrl() {
    var id = youtubeIdFromLocation();
    if (id) return 'https://www.youtube.com/watch?v=' + id;
    try {
      if (/tiktok\.com/.test(location.host) && /\/video\//.test(location.pathname))
        return location.origin + location.pathname;
    } catch (e) {}
    return location.href;
  }
  function skipAds() {
    var sels = [
      '.ytp-ad-skip-button',
      '.ytp-ad-skip-button-modern',
      '.ytp-skip-ad-button',
      '.ytp-ad-skip-button-container button',
      '.ytp-ad-skip-button-slot button',
      '.ytp-ad-overlay-close-button',
      'button.ytp-ad-skip-button-modern',
      '.ytm-skip'
    ];
    sels.forEach(function(s){
      document.querySelectorAll(s).forEach(function(b){ try { b.click(); } catch(e){} });
    });
    document.querySelectorAll('button, .ytp-ad-skip-button-text, .ytp-skip-ad-button__text').forEach(function(b){
      var t = (b.innerText || b.getAttribute('aria-label') || '').toLowerCase();
      if (t.indexOf('skip') >= 0 || t.indexOf('omitir') >= 0 || t.indexOf('saltar') >= 0) {
        try { b.click(); } catch(e){}
      }
    });
  }
  if (!window.__dovimuHooked) {
    window.__dovimuHooked = true;
    setInterval(function(){
      skipAds();
      try {
        var u = currentUrl();
        if (u && window.Dovimu) Dovimu.videoUrl(u);
      } catch(e){}
    }, 700);
  }
  skipAds();
  try {
    var u = currentUrl();
    if (u && window.Dovimu) Dovimu.videoUrl(u);
  } catch(e){}
})();
"""
