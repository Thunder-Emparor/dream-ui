package com.dream.ui

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

enum class ShizukuState {
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    READY
}

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val usedShizuku: Boolean,
    val error: String = ""
) {
    val ok: Boolean get() = exitCode == 0 && error.isEmpty()
    fun combinedOutput(): String = buildString {
        if (stdout.isNotBlank()) append(stdout.trimEnd())
        if (stderr.isNotBlank()) {
            if (isNotEmpty()) append("\n")
            append("[stderr] ").append(stderr.trimEnd())
        }
        if (error.isNotBlank()) {
            if (isNotEmpty()) append("\n")
            append("[error] ").append(error)
        }
    }
}

/**
 * Real Shizuku API (13.1.5) wrapper with graceful non-Shizuku fallback.
 *
 * Uses a blocking `proc.waitFor()` on a dedicated watcher thread instead of
 * `proc.waitFor(timeout, unit)` + `proc.exitValue()`, avoiding the classic
 * `ShizukuRemoteProcess` bug that throws `IllegalThreadStateException: process hasn't exited`
 * on HyperOS/Android 14–16.
 */
object ShizukuShell {
    const val REQ_CODE = 4201
    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        if (!isBinderAlive()) false
        else if (Shizuku.isPreV11()) false
        else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun state(context: Context): ShizukuState = when {
        !isBinderAlive() -> if (isInstalled(context)) ShizukuState.NOT_RUNNING else ShizukuState.NOT_INSTALLED
        !hasPermission() -> ShizukuState.PERMISSION_REQUIRED
        else -> ShizukuState.READY
    }

    fun stateLabel(context: Context): String = when (state(context)) {
        ShizukuState.NOT_INSTALLED -> "Shizuku not installed (fallback mode active)"
        ShizukuState.NOT_RUNNING -> "Shizuku installed but not running"
        ShizukuState.PERMISSION_REQUIRED -> "Shizuku running — tap Grant Permission"
        ShizukuState.READY -> "Shizuku READY (uid=${safeUid()})"
    }

    fun safeUid(): Int = try {
        if (isBinderAlive()) Shizuku.getUid() else -1
    } catch (_: Throwable) {
        -1
    }

    fun requestPermission(): Boolean = try {
        if (!isBinderAlive() || Shizuku.isPreV11()) false
        else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) true
        else {
            Shizuku.requestPermission(REQ_CODE)
            true
        }
    } catch (_: Throwable) {
        false
    }

    fun exec(command: String, timeoutSec: Long = 25L): ShellResult =
        runInternal(command, inputFile = null, timeoutSec = timeoutSec)

    /**
     * Streams [inputFile] directly into the Shizuku shell process's stdin (e.g. `cat > /sdcard/...`).
     * Works even on HyperOS builds where shell UID 2000 cannot directly read `/Android/data/<pkg>/`.
     */
    fun execWithInput(command: String, inputFile: File, timeoutSec: Long = 60L): ShellResult =
        runInternal(command, inputFile = inputFile, timeoutSec = timeoutSec)

    /**
     * Streams stdout of a Shizuku shell command directly into [destFile] (e.g. `cat '/sdcard/...mtz'`).
     * Reliable fallback when shell cannot write directly into the app's cacheDir.
     */
    fun execReadToFile(command: String, destFile: File, timeoutSec: Long = 90L): ShellResult {
        if (!isBinderAlive()) {
            return ShellResult(-1, "", "", usedShizuku = false, error = "Shizuku binder not running")
        }
        if (!hasPermission()) {
            return ShellResult(-1, "", "", usedShizuku = false, error = "Shizuku permission not granted")
        }
        var proc: Process? = null
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val p = proc
            runCatching { p.outputStream.close() }

            val errBuf = StringBuilder()
            val copyErr = AtomicReference<Throwable?>(null)
            val tOut = Thread {
                try {
                    destFile.parentFile?.mkdirs()
                    destFile.outputStream().use { os ->
                        p.inputStream.use { ins ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                os.write(buf, 0, n)
                            }
                            os.flush()
                        }
                    }
                } catch (t: Throwable) {
                    copyErr.set(t)
                }
            }.apply { start() }
            val tErr = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(p.errorStream)).useLines { lines ->
                        lines.forEach { errBuf.append(it).append('\n') }
                    }
                }
            }.apply { start() }

            val exitCode = AtomicInteger(Int.MIN_VALUE)
            val waitErr = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(1)
            val tWait = Thread {
                try {
                    exitCode.set(p.waitFor())
                } catch (t: Throwable) {
                    waitErr.set(t)
                } finally {
                    latch.countDown()
                }
            }.apply { start() }

            if (!latch.await(timeoutSec, TimeUnit.SECONDS)) {
                runCatching { p.destroyForcibly() }
                tWait.join(500)
                return ShellResult(-2, "", errBuf.toString(), true, "Timed out after ${timeoutSec}s")
            }
            tOut.join(3000)
            tErr.join(2000)
            val code = exitCode.get()
            val errMsg = when {
                waitErr.get() != null -> waitErr.get()?.message ?: "waitFor error"
                copyErr.get() != null -> copyErr.get()?.message ?: "read error"
                code == Int.MIN_VALUE -> "Could not read process exit code"
                else -> ""
            }
            ShellResult(if (code == Int.MIN_VALUE) -1 else code, "", errBuf.toString(), true, errMsg)
        } catch (t: Throwable) {
            ShellResult(-1, "", "", usedShizuku = false, error = t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    private fun runInternal(command: String, inputFile: File?, timeoutSec: Long): ShellResult {
        if (!isBinderAlive()) {
            return ShellResult(-1, "", "", usedShizuku = false, error = "Shizuku binder not running")
        }
        if (!hasPermission()) {
            return ShellResult(-1, "", "", usedShizuku = false, error = "Shizuku permission not granted")
        }
        var proc: Process? = null
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val p = proc

            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val stdinErr = AtomicReference<Throwable?>(null)

            val tOut = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(p.inputStream)).useLines { lines ->
                        lines.forEach { outBuf.append(it).append('\n') }
                    }
                }
            }.apply { start() }

            val tErr = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(p.errorStream)).useLines { lines ->
                        lines.forEach { errBuf.append(it).append('\n') }
                    }
                }
            }.apply { start() }

            val tIn = if (inputFile != null) {
                Thread {
                    try {
                        p.outputStream.use { os ->
                            inputFile.inputStream().use { ins ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n <= 0) break
                                    os.write(buf, 0, n)
                                }
                                os.flush()
                            }
                        }
                    } catch (t: Throwable) {
                        stdinErr.set(t)
                        runCatching { p.outputStream.close() }
                    }
                }.apply { start() }
            } else {
                runCatching { p.outputStream.close() }
                null
            }

            // Wait using blocking waitFor() on a watcher thread so exitCode is ALWAYS finalized
            val exitCode = AtomicInteger(Int.MIN_VALUE)
            val waitErr = AtomicReference<Throwable?>(null)
            val latch = CountDownLatch(1)
            val tWait = Thread {
                try {
                    exitCode.set(p.waitFor())
                } catch (t: Throwable) {
                    waitErr.set(t)
                } finally {
                    latch.countDown()
                }
            }.apply { start() }

            val finished = latch.await(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                runCatching { p.destroyForcibly() }
                tWait.join(500)
                tIn?.join(500)
                return ShellResult(
                    -2,
                    outBuf.toString(),
                    errBuf.toString(),
                    usedShizuku = true,
                    error = "Timed out after ${timeoutSec}s"
                )
            }

            tIn?.join(2000)
            tOut.join(2000)
            tErr.join(2000)

            val wErr = waitErr.get()
            val sErr = stdinErr.get()
            val code = exitCode.get()
            val errMsg = when {
                wErr != null -> wErr.message ?: wErr.javaClass.simpleName
                code == Int.MIN_VALUE -> "Could not read process exit code"
                sErr != null && code != 0 -> "stdin write error: ${sErr.message}"
                else -> ""
            }
            ShellResult(
                exitCode = if (code == Int.MIN_VALUE) -1 else code,
                stdout = outBuf.toString(),
                stderr = errBuf.toString(),
                usedShizuku = true,
                error = errMsg
            )
        } catch (t: Throwable) {
            ShellResult(-1, "", "", usedShizuku = false, error = t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
