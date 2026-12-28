package com.dream.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest

data class CopiedTheme(
    val file: File,
    val displayName: String,
    val sha256: String
)

/**
 * Tiny zero-dependency `.mtz` applier using Shizuku + explicit ThemeManager hand-off.
 * Saves the last `.mtz` to `filesDir/current_theme.mtz` so Guard/Boot can keep it protected.
 */
object ThemeApplier {

    const val MIUI_THEME_DIR = "/storage/emulated/0/MIUI/theme"
    const val THEME_MANAGER_PKG = "com.android.thememanager"
    private const val DEDUPE_WINDOW_MS = 5_000L

    private val lock = Any()
    private val inFlightHashes = mutableSetOf<String>()

    fun savedMtz(context: Context): File = File(context.filesDir, "current_theme.mtz")

    fun copyFromUri(context: Context, uri: Uri, strictMtzCheck: Boolean = false): CopiedTheme {
        val rawName = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "theme.mtz"

        val tmp = File(context.filesDir, "incoming_theme.tmp")
        var copiedDirect = false

        try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                tmp.outputStream().use { os -> ins.copyTo(os) }
                copiedDirect = true
            }
        } catch (_: Throwable) {
        }

        // Scoped-storage fallback for file:// URIs when Shizuku is running
        if (!copiedDirect && uri.scheme.equals("file", ignoreCase = true)) {
            val fsPath = uri.path
            if (!fsPath.isNullOrBlank() && ShizukuShell.state(context) == ShizukuState.READY) {
                val res = ShizukuShell.execReadToFile("cat ${ShizukuShell.quote(fsPath)}", tmp, 90)
                copiedDirect = res.ok && tmp.exists() && tmp.length() > 0L
            }
        }

        if (!copiedDirect || !tmp.exists() || tmp.length() <= 0L) {
            tmp.delete()
            error("Cannot read selected .mtz")
        }

        if (strictMtzCheck && !rawName.lowercase().endsWith(".mtz") && !looksLikeZip(tmp)) {
            tmp.delete()
            error("Please share a .mtz theme file")
        }

        val sha256 = sha256Of(tmp)
        val dest = savedMtz(context)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        return CopiedTheme(dest, rawName, sha256)
    }

    private fun looksLikeZip(file: File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val hdr = ByteArray(2)
            ins.read(hdr) == 2 && hdr[0] == 0x50.toByte() && hdr[1] == 0x4B.toByte()
        }
    }.getOrDefault(false)

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Prevents duplicate rapid/in-flight triggers for the same `.mtz` content hash. */
    fun tryBeginApply(context: Context, sha256: String): Boolean = synchronized(lock) {
        if (!inFlightHashes.add(sha256)) return false
        val prefs = GuardService.prefs(context)
        val lastHash = prefs.getString("last_apply_hash", null)
        val lastTs = prefs.getLong("last_apply_ts", 0L)
        if (lastHash == sha256 && System.currentTimeMillis() - lastTs < DEDUPE_WINDOW_MS) {
            inFlightHashes.remove(sha256)
            return false
        }
        true
    }

    fun endApply(context: Context, sha256: String, succeeded: Boolean) = synchronized(lock) {
        inFlightHashes.remove(sha256)
        if (succeeded) {
            GuardService.prefs(context).edit()
                .putString("last_apply_hash", sha256)
                .putLong("last_apply_ts", System.currentTimeMillis())
                .apply()
        }
    }

    fun applyFile(context: Context, mtzFile: File, displayName: String = mtzFile.name): String {
        val shizukuReady = ShizukuShell.state(context) == ShizukuState.READY
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .let { if (it.lowercase().endsWith(".mtz")) it else "$it.mtz" }
        val dest = "$MIUI_THEME_DIR/$safeName"
        var pushedToMiui = false

        if (shizukuReady) {
            val qDir = ShizukuShell.quote(MIUI_THEME_DIR)
            val qSrc = ShizukuShell.quote(mtzFile.absolutePath)
            val qDest = ShizukuShell.quote(dest)

            val cp = ShizukuShell.exec("mkdir -p $qDir && cp -f $qSrc $qDest && chmod 644 $qDest && stat -c '%s' $qDest", 45)
            pushedToMiui = if (cp.ok && cp.stdout.trim().toLongOrNull() == mtzFile.length()) true else {
                val st = ShizukuShell.execWithInput("mkdir -p $qDir && cat > $qDest && chmod 644 $qDest && stat -c '%s' $qDest", mtzFile, 90)
                st.ok
            }
            LogUtil.info(context, "Shizuku push $safeName -> $pushedToMiui")

            boostAndSuppress(context)

            if (hasApplyScreenshotActivity(context)) {
                val targetPath = if (pushedToMiui) dest else mtzFile.absolutePath
                val elevated = ShizukuShell.exec(
                    "am start -n $THEME_MANAGER_PKG/.ApplyThemeForScreenshot " +
                        "--es theme_file_path ${ShizukuShell.quote(targetPath)} " +
                        "--es api_called_from ${ShizukuShell.quote(THEME_MANAGER_PKG)}"
                )
                if (elevated.ok && !elevated.combinedOutput().contains("Error", ignoreCase = true)) {
                    return "Applied via Shizuku + Guard"
                }
            }
        }

        if (hasApplyScreenshotActivity(context)) {
            val directOk = runCatching {
                context.startActivity(Intent().apply {
                    setClassName(THEME_MANAGER_PKG, "com.android.thememanager.ApplyThemeForScreenshot")
                    putExtra("theme_file_path", mtzFile.absolutePath)
                    putExtra("api_called_from", THEME_MANAGER_PKG)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                true
            }.getOrDefault(false)
            if (directOk) return "Sent to ThemeManager + Guard"
        }

        return openInThemeManagerOnce(context, safeName, pushedToMiui)
    }

    private fun hasApplyScreenshotActivity(context: Context): Boolean {
        val probe = Intent().setClassName(THEME_MANAGER_PKG, "com.android.thememanager.ApplyThemeForScreenshot")
        return context.packageManager.resolveActivity(probe, 0) != null
    }

    private fun openInThemeManagerOnce(context: Context, safeName: String, pushedToMiui: Boolean): String {
        val pm = context.packageManager
        val uri = Uri.parse("content://${context.packageName}.provider/theme/${Uri.encode(safeName)}")
        val mimeTypes = listOf(
            "application/x-mtz",
            "application/vnd.miui.theme",
            "application/mtz",
            "application/octet-stream",
            "application/zip",
            "*/*"
        )

        for (mime in mimeTypes) {
            val probe = Intent(Intent.ACTION_VIEW).apply {
                setPackage(THEME_MANAGER_PKG)
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val match = pm.queryIntentActivities(probe, 0)
                .firstOrNull { it.activityInfo?.packageName == THEME_MANAGER_PKG && it.activityInfo.exported }
                ?: continue

            val launched = runCatching {
                probe.component = ComponentName(match.activityInfo.packageName, match.activityInfo.name)
                context.startActivity(probe)
                true
            }.getOrDefault(false)
            if (launched) return "Opened ThemeManager import + Guard"
        }

        val tmHome = pm.getLaunchIntentForPackage(THEME_MANAGER_PKG)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tmHome != null) {
            val launched = runCatching {
                context.startActivity(tmHome)
                true
            }.getOrDefault(false)
            if (launched) {
                return if (pushedToMiui) {
                    "Saved to MIUI/theme — import in Themes → Mine"
                } else {
                    "Themes opened — import theme + Guard active"
                }
            }
        }
        return if (pushedToMiui) "Saved to MIUI/theme & Guard active" else "Saved & Guard active"
    }

    fun boostAndSuppress(context: Context) {
        if (ShizukuShell.state(context) != ShizukuState.READY) return
        val pkg = ShizukuShell.quote(context.packageName)
        ShizukuShell.exec("pm grant $pkg android.permission.POST_NOTIFICATIONS 2>/dev/null")
        ShizukuShell.exec("dumpsys deviceidle whitelist +$pkg 2>/dev/null")
        ShizukuShell.exec("cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null")
        ShizukuShell.exec("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null")
        ShizukuShell.exec("cmd appops set $pkg AUTO_START allow 2>/dev/null")
        for (jobId in listOf(128, 32, 513)) {
            ShizukuShell.exec("cmd jobscheduler cancel $THEME_MANAGER_PKG $jobId 2>/dev/null")
        }
    }
}
