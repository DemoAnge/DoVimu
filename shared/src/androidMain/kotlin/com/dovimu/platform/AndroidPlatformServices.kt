package com.dovimu.platform

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import com.dovimu.shared.R
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.flow.Flow

private val BRAVE_PACKAGES = listOf(
    "com.brave.browser",
    "com.brave.browser_beta",
    "com.brave.browser_nightly",
)

actual fun createPlatformServices(): PlatformServices {
    val context = AndroidApp.context
    return object : PlatformServices {
        override val settings: SettingsStore = AndroidSettingsStore(context)
        override val fileSaver: FileSaver = AndroidFileSaver(context)
        override val httpEngine = OkHttp.create()

        override fun openFile(uri: String, mime: String?): String? {
            return try {
                val parsed = Uri.parse(uri)
                val view = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(parsed, mime ?: context.contentResolver.getType(parsed) ?: "*/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val chooser = Intent.createChooser(view, "Abrir con").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(chooser)
                null
            } catch (error: ActivityNotFoundException) {
                CrashReporter.recordNonFatal(error)
                "No hay una app para abrir este archivo."
            } catch (error: Exception) {
                CrashReporter.recordNonFatal(error)
                error.toUserMessage()
            }
        }

        override fun notifyDownload(
            jobId: String,
            title: String,
            status: String,
            progress: Int,
            speedLabel: String?,
            localUri: String?,
            mime: String?,
            error: String?,
        ) {
            DownloadNotificationController.sync(
                jobId = jobId,
                title = title,
                status = status,
                progress = progress,
                speedLabel = speedLabel,
                localUri = localUri,
                mime = mime,
                error = error,
            )
        }

        override fun cancelDownloadNotification(jobId: String) {
            DownloadNotificationController.cancel(jobId)
        }

        override fun hasBrave(): Boolean = BRAVE_PACKAGES.any { pkg ->
            runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
        }

        override fun observeIncomingDownloads(): Flow<String> = IncomingDownloads.urls

        override fun openInBrave(url: String): Boolean {
            val parsed = runCatching {
                val raw = url.trim().ifBlank { "https://m.youtube.com" }
                val withScheme = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
                Uri.parse(withScheme)
            }.getOrElse { Uri.parse("https://m.youtube.com") }
            if (parsed.scheme != "http" && parsed.scheme != "https") {
                return false
            }
            val downloadIcon = runCatching { vectorBitmap(context, R.drawable.ic_stat_download) }
                .getOrElse { createBitmap(48, 48) }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val downloadIntent = PendingIntent.getBroadcast(
                context,
                1001,
                Intent(context, BraveDownloadReceiver::class.java).setAction(IncomingDownloads.ACTION),
                piFlags,
            )
            for (pkg in BRAVE_PACKAGES) {
                if (runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull() == null) continue
                val opened = runCatching {
                    val tabs = CustomTabsIntent.Builder()
                        .setShowTitle(true)
                        .setUrlBarHidingEnabled(false)
                        .setShareState(CustomTabsIntent.SHARE_STATE_ON)
                        .setActionButton(downloadIcon, "Descargar", downloadIntent, true)
                        .addMenuItem("Descargar video", downloadIntent)
                        .build()
                    tabs.intent.`package` = pkg
                    tabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    tabs.launchUrl(context, parsed)
                    true
                }.recoverCatching {
                    val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                        `package` = pkg
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true
                }
                if (opened.isSuccess) return true
                opened.exceptionOrNull()?.let(CrashReporter::recordNonFatal)
            }
            val store = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=com.brave.browser"),
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            return try {
                context.startActivity(store)
                false
            } catch (error: ActivityNotFoundException) {
                runCatching {
                    context.startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=com.brave.browser"),
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                    )
                }.onFailure(CrashReporter::recordNonFatal)
                false
            } catch (error: Exception) {
                CrashReporter.recordNonFatal(error)
                false
            }
        }
    }
}

private fun vectorBitmap(context: android.content.Context, drawableId: Int): Bitmap {
    val drawable = ContextCompat.getDrawable(context, drawableId)
        ?: return createBitmap(48, 48)
    val width = drawable.intrinsicWidth.coerceAtLeast(48)
    val height = drawable.intrinsicHeight.coerceAtLeast(48)
    val bitmap = createBitmap(width, height)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, canvas.width, canvas.height)
    drawable.draw(canvas)
    return bitmap
}
