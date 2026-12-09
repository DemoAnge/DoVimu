package com.dovimu.platform

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * Keeps a single WebView for the in-app browser so switching tabs
 * (Descargas / Buscar) does not wipe history or the playing video.
 */
object PersistentWebView {
    var lastLoadId: Long = -1L
    var lastExtractId: Long = -1L
    var lastActive: Boolean = true
    var clientsBound: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var instance: WebView? = null

    fun current(): WebView? {
        val existing = instance ?: return null
        if (isDead(existing)) {
            drop(existing)
            return null
        }
        return existing
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun obtain(context: Context): WebView {
        current()?.let { existing ->
            if (contextIsDead(existing.context) && context.applicationContext != existing.context) {
                drop(existing)
            } else {
                detach(existing)
                return existing
            }
        }
        val created = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            val ua = settings.userAgentString.orEmpty()
            if (ua.isNotBlank()) {
                settings.userAgentString = ua.replace("; wv", "").replace("Version/4.0 ", "")
            }
            runCatching {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }.onFailure(CrashReporter::recordNonFatal)
        }
        instance = created
        clientsBound = false
        return created
    }

    fun run(block: WebView.() -> Unit) {
        val web = current() ?: return
        val action = Runnable {
            runCatching {
                if (!isDead(web)) web.block()
            }.onFailure(CrashReporter::recordNonFatal)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    fun release(destroy: Boolean) {
        val web = instance ?: return
        runCatching { web.onPause() }
        detach(web)
        if (destroy) drop(web)
    }

    private fun detach(web: WebView) {
        runCatching {
            (web.parent as? ViewGroup)?.removeView(web)
        }.onFailure(CrashReporter::recordNonFatal)
    }

    private fun drop(web: WebView) {
        detach(web)
        runCatching { web.destroy() }.onFailure(CrashReporter::recordNonFatal)
        if (instance === web) {
            instance = null
            clientsBound = false
        }
    }

    private fun isDead(web: WebView): Boolean {
        return runCatching {
            val method = WebView::class.java.methods.firstOrNull { it.name == "isDestroyed" }
            method?.invoke(web) as? Boolean ?: false
        }.getOrDefault(false)
    }

    private fun contextIsDead(context: Context): Boolean {
        val activity = context as? Activity ?: return false
        return runCatching { activity.isDestroyed || activity.isFinishing }.getOrDefault(true)
    }
}
