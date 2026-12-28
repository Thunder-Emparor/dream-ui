package com.dream.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Invisible, zero-UI trampoline Activity.
 * Triggered ONLY when opening or sharing an `.mtz` file with Dream UI:
 * supports ACTION_VIEW, ACTION_SEND, and ACTION_SEND_MULTIPLE across all file managers/apps,
 * copies & validates the `.mtz` while URI grant is valid, deduplicates rapid/duplicate intents,
 * applies once via Shizuku + ThemeManager, starts GuardService, and finishes cleanly.
 */
class ApplyActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    private fun handleIncoming(incoming: Intent?) {
        val uri = extractUri(incoming)
        if (uri == null) {
            Toast.makeText(applicationContext, "No .mtz file received", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val appCtx = applicationContext
        val isShare = incoming?.action == Intent.ACTION_SEND || incoming?.action == Intent.ACTION_SEND_MULTIPLE
        Toast.makeText(appCtx, "Applying theme…", Toast.LENGTH_SHORT).show()
        GuardService.start(appCtx)

        executor.execute {
            var copiedSha: String? = null
            var applied = false
            val msg = try {
                val copied = ThemeApplier.copyFromUri(appCtx, uri, strictMtzCheck = isShare)
                copiedSha = copied.sha256

                if (!ThemeApplier.tryBeginApply(appCtx, copied.sha256)) {
                    null
                } else {
                    awaitShizukuPermissionIfNeeded(appCtx)
                    val out = ThemeApplier.applyFile(appCtx, copied.file, copied.displayName)
                    applied = true
                    out
                }
            } catch (e: Exception) {
                LogUtil.failed(appCtx, "Apply failed: ${e.message}")
                e.message ?: "Apply failed"
            } finally {
                copiedSha?.let { ThemeApplier.endApply(appCtx, it, applied) }
                mainHandler.post {
                    if (!isFinishing && !isDestroyed) finish()
                }
            }

            if (msg != null) {
                mainHandler.post {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun awaitShizukuPermissionIfNeeded(context: Context) {
        if (ShizukuShell.state(context) != ShizukuState.PERMISSION_REQUIRED) return
        val latch = CountDownLatch(1)
        val listener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == ShizukuShell.REQ_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    LogUtil.info(context, "Shizuku permission granted")
                }
                latch.countDown()
            }
        }
        try {
            Shizuku.addRequestPermissionResultListener(listener)
            mainHandler.post { ShizukuShell.requestPermission() }
            latch.await(15, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        } finally {
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUri(incoming: Intent?): Uri? {
        if (incoming == null) return null

        incoming.data?.let { return it }

        if (incoming.action == Intent.ACTION_SEND) {
            val streamUri = if (Build.VERSION.SDK_INT >= 33) {
                incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                incoming.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (streamUri != null) return streamUri
        }

        if (incoming.action == Intent.ACTION_SEND_MULTIPLE) {
            val list = if (Build.VERSION.SDK_INT >= 33) {
                incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                incoming.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
            val first = list?.firstOrNull()
            if (first != null) return first
        }

        incoming.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { return it }
            }
        }

        val text = incoming.getStringExtra(Intent.EXTRA_TEXT)?.trim()
        if (!text.isNullOrEmpty()) {
            if (text.startsWith("file://") || text.startsWith("content://")) {
                return Uri.parse(text)
            }
            if (text.startsWith("/") && text.lowercase().endsWith(".mtz")) {
                return Uri.fromFile(File(text))
            }
        }
        return null
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}
