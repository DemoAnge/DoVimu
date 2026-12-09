package com.dovimu.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BraveDownloadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val url = intent.dataString
                ?: intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
            IncomingDownloads.offer(url)
            IncomingDownloads.bringAppToFront(context)
        }.onFailure(CrashReporter::recordNonFatal)
    }
}
