package com.dovimu.platform

import android.content.Context
import android.content.Intent
import com.dovimu.data.canonicalizeMediaUrl
import com.dovimu.data.looksLikeUrl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object IncomingDownloads {
    const val ACTION = "com.dovimu.action.DOWNLOAD_URL"

    private val _urls = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 16)
    val urls: Flow<String> = _urls.asSharedFlow()

    @Volatile
    private var lastOffered: String? = null

    fun offer(raw: String?) {
        val url = runCatching { canonicalizeMediaUrl(raw.orEmpty()) }.getOrDefault("")
        if (!looksLikeUrl(url)) return
        if (url == lastOffered) return
        lastOffered = url
        _urls.tryEmit(url)
    }

    fun bringAppToFront(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        runCatching { context.startActivity(launch) }.onFailure(CrashReporter::recordNonFatal)
    }
}
