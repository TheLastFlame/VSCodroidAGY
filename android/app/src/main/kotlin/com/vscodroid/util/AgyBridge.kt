package com.vscodroid.util

import android.content.Context
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket

/**
 * Integrates VSCodroid with the Antigravity (com.agy) userspace when KernelSU/root
 * access is granted. Falls back transparently to stock VSCodroid when root or
 * /data/user/0/com.agy/files is unavailable (including JVM unit tests).
 */
object AgyBridge {
    private const val TAG = "AgyBridge"
    const val AGY_HOME = "/data/user/0/com.agy/files"
    const val AGY_PREFIX = "$AGY_HOME/usr"
    const val AGY_PROJECTS = "$AGY_HOME/projects"
    private val SU_CANDIDATES = arrayOf("/system/bin/su", "/sbin/su", "/debug_ramdisk/su", "su")

    @Volatile
    private var cachedSuBin: String? = null

    @Volatile
    private var cachedAgyUid: Int? = null

    @Volatile
    private var probeDone = false

    fun isAgyPath(path: String?): Boolean {
        if (path == null) return false
        return path == AGY_HOME || path.startsWith("$AGY_HOME/")
    }

    /**
     * Detects whether root (`su -mm`) is available and `/data/user/0/com.agy/files/usr` exists.
     * Returns the numeric UID of `com.agy`, or null if unavailable.
     */
    @Synchronized
    fun detectAgyUid(): Int? {
        if (probeDone && cachedAgyUid != null) return cachedAgyUid
        probeDone = true
        if (!File("/system/bin/su").exists() && !File("/sbin/su").exists()) {
            return null
        }
        for (suBin in SU_CANDIDATES) {
            try {
                val p = ProcessBuilder(
                    suBin, "-mm", "-c",
                    "test -d '$AGY_PREFIX' && stat -c '%u' '$AGY_HOME'"
                ).redirectErrorStream(true).start()
                val out = BufferedReader(InputStreamReader(p.inputStream)).use { it.readText().trim() }
                if (p.waitFor() == 0) {
                    val uid = out.lines().lastOrNull()?.trim()?.toIntOrNull()
                    if (uid != null && uid > 0) {
                        cachedSuBin = suBin
                        cachedAgyUid = uid
                        Logger.i(TAG, "AGY environment detected (uid=$uid, su=$suBin)")
                        return uid
                    }
                }
            } catch (_: Exception) {
                // Ignore on non-rooted devices and JVM unit tests.
            }
        }
        return null
    }

    fun defaultProjectsDirOrNull(): String? =
        if (detectAgyUid() != null) AGY_PROJECTS else null

    fun pickBackendTcpPort(): Int =
        ServerSocket(0).use { it.localPort }

    /**
     * Ensures Machine/settings.json uses AGY's own bash, git, python3 and rust-analyzer
     * instead of VSCodroid's bundled toolchain and libtermux-exec.so preload.
     */
    fun ensureAgySettings(context: Context) {
        try {
            val settingsFile = File(Environment.getMachineSettingsPath(context))
            settingsFile.parentFile?.mkdirs()
            val root = if (settingsFile.isFile) {
                runCatching { JSONObject(settingsFile.readText()) }.getOrElse { JSONObject() }
            } else {
                JSONObject()
            }
            root.put("terminal.integrated.env.linux", JSONObject())
            root.put("terminal.integrated.defaultProfile.linux", "bash")
            val bashProfile = JSONObject().apply {
                put("path", "$AGY_PREFIX/bin/bash")
                put("args", JSONArray())
                put("icon", "terminal-bash")
            }
            val profiles = root.optJSONObject("terminal.integrated.profiles.linux") ?: JSONObject()
            profiles.put("bash", bashProfile)
            root.put("terminal.integrated.profiles.linux", profiles)
            root.put("git.path", "$AGY_PREFIX/bin/git")
            root.put("python.defaultInterpreterPath", "$AGY_PREFIX/bin/python3")
            root.put("rust-analyzer.server.path", "$AGY_PREFIX/bin/rust-analyzer")
            settingsFile.writeText(root.toString(4))
        } catch (e: Exception) {
            Logger.w(TAG, "Could not update Machine/settings.json for AGY: ${e.message}")
        }
    }

    /**
     * Builds a ProcessBuilder that launches VSCodroid's patched Code-OSS server
     * under AGY's UID (`com.agy`) with AGY's full toolchain environment (`cargo`,
     * `rustc`, `node`, `git`, `pkg`, `bash`, TLS certs) and VSCodroid's own Node
     * runtime and extensions directory.
     */
    fun buildServerProcessBuilder(
        context: Context,
        agyUid: Int,
        nodePath: String,
        serverScript: String,
        backendPort: Int,
        env: Map<String, String>,
        runId: String,
        heapMb: Int,
    ): ProcessBuilder {
        val suBin = cachedSuBin ?: "/system/bin/su"
        val vscUid = Process.myUid()
        val filesDir = context.filesDir.absolutePath
        val cacheDir = context.cacheDir.absolutePath
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val tokenPath = Environment.getConnectionTokenPath(context)
        val userDataDir = Environment.getUserDataDir(context)

        ensureAgySettings(context)

        val mergedEnv = LinkedHashMap<String, String>(env)
        mergedEnv["HOME"] = AGY_HOME
        mergedEnv["PREFIX"] = AGY_PREFIX
        mergedEnv["PROJECTS_DIR"] = AGY_PROJECTS
        mergedEnv["SHELL"] = "$AGY_PREFIX/bin/bash"
        mergedEnv["VSCODROID_SERVER_RUN_ID"] = runId
        mergedEnv["GIT_CONFIG_NOSYSTEM"] = "1"
        mergedEnv["GIT_ATTR_NOSYSTEM"] = "1"
        mergedEnv["SSL_CERT_FILE"] = "$AGY_PREFIX/etc/tls/cert.pem"
        mergedEnv["CURL_CA_BUNDLE"] = "$AGY_PREFIX/etc/tls/cert.pem"
        mergedEnv["GIT_SSL_CAINFO"] = "$AGY_PREFIX/etc/tls/cert.pem"
        mergedEnv["OPENSSL_CONF"] = "$AGY_PREFIX/etc/tls/openssl.cnf"
        mergedEnv["OPENSSL_MODULES"] = "$AGY_PREFIX/lib/ossl-modules"
        mergedEnv["TERMINFO"] = "$AGY_PREFIX/share/terminfo"
        mergedEnv["TMPDIR"] = "$AGY_PREFIX/tmp"
        mergedEnv["PATH"] = listOf(
            "$AGY_HOME/.cargo/bin",
            "$AGY_PREFIX/bin",
            nativeLibDir,
            Environment.getTrampolineBinDir(context),
            "$filesDir/usr/bin",
            "/system/bin"
        ).joinToString(":")
        // Keep VSCodroid's nativeLibDir first for libnode.so, followed by AGY's libs.
        mergedEnv["LD_LIBRARY_PATH"] = listOf(
            nativeLibDir,
            "$filesDir/usr/lib",
            "$AGY_PREFIX/lib"
        ).joinToString(":")
        // Let AGY's bash/python use AGY's own config rather than VSCodroid's bundled Python.
        mergedEnv.remove("PYTHONHOME")
        mergedEnv.remove("BASH_ENV")

        val exportLines = StringBuilder()
        for ((k, v) in mergedEnv) {
            if (!k.matches(Regex("^[A-Za-z_][A-Za-z0-9_]*$"))) continue
            exportLines.append("export ").append(k).append('=').append(shQuote(v)).append('\n')
        }

        val nodeArgs = listOf(
            nodePath,
            "--max-old-space-size=$heapMb",
            serverScript,
            "--host=127.0.0.1",
            "--port=$backendPort",
            "--extensions-dir=${Environment.getExtensionsDir(context)}",
            "--user-data-dir=${Environment.getUserDataDir(context)}",
            "--server-data-dir=${Environment.getUserDataDir(context)}",
            "--logsPath=${Environment.getLogsDir(context)}",
            "--log=info"
        ).joinToString(" ") { shQuote(it) }

        val innerCmd = buildString {
            append(exportLines)
            append("umask 002\n")
            append("cd ").append(shQuote(AGY_PROJECTS)).append(" 2>/dev/null || cd ").append(shQuote(AGY_HOME)).append('\n')
            append("exec ").append(nodeArgs)
        }

        // Prepare inotify limit, shared token, and setgid group write access on VSCodroid's
        // data dirs so AGY_UID (with supplementary group vscUid) and VSCodroid's own UID
        // can both read/write settings, token, extensions, logs, and pid notes.
        val outerScript = buildString {
            append("if [ -w /proc/sys/fs/inotify/max_user_watches ]; then echo 524288 > /proc/sys/fs/inotify/max_user_watches 2>/dev/null || true; fi\n")
            append("mkdir -p ").append(shQuote("$AGY_PREFIX/tmp")).append(' ')
                .append(shQuote(Environment.getExtensionsDir(context))).append(' ')
                .append(shQuote(userDataDir)).append(' ')
                .append(shQuote("$userDataDir/data")).append(' ')
                .append(shQuote("$userDataDir/data/User")).append(' ')
                .append(shQuote("$userDataDir/data/Machine")).append(' ')
                .append(shQuote(Environment.getLogsDir(context))).append('\n')
            // Pre-create token owned by vscUid with mode 0660 so both app and server can read it.
            append("if [ ! -s ").append(shQuote(tokenPath)).append(" ]; then cat /proc/sys/kernel/random/uuid > ")
                .append(shQuote(tokenPath)).append(" 2>/dev/null || true; fi\n")
            append("chown ").append(vscUid).append(':').append(vscUid).append(' ').append(shQuote(tokenPath)).append(" 2>/dev/null || true\n")
            append("chmod 660 ").append(shQuote(tokenPath)).append(" 2>/dev/null || true\n")
            val appRoot = File(filesDir).parent ?: filesDir
            append("chmod 751 ").append(shQuote(appRoot)).append(" 2>/dev/null || true\n")
            append("chmod 771 ").append(shQuote(filesDir)).append(' ').append(shQuote(cacheDir)).append(" 2>/dev/null || true\n")
            append("chmod -R g+rX ").append(shQuote("$filesDir/usr")).append(" 2>/dev/null || true\n")
            append("chgrp -R ").append(vscUid).append(' ')
                .append(shQuote("$filesDir/home")).append(' ')
                .append(shQuote("$filesDir/server")).append(' ')
                .append(shQuote("$cacheDir/tmp")).append(" 2>/dev/null || true\n")
            append("chmod -R g+rwX ")
                .append(shQuote("$filesDir/home")).append(' ')
                .append(shQuote("$filesDir/server")).append(' ')
                .append(shQuote(Environment.getLogsDir(context))).append(' ')
                .append(shQuote("$cacheDir/tmp")).append(" 2>/dev/null || true\n")
            append("find ").append(shQuote(userDataDir)).append(' ').append(shQuote("$filesDir/server"))
                .append(" -type d -exec chmod 2770 {} + 2>/dev/null || true\n")
            append("exec ").append(shQuote(suBin))
                .append(" -g ").append(agyUid)
                .append(" -G ").append(vscUid)
                .append(" -G 3003 -G 1077 -G 9997 ")
                .append(agyUid)
                .append(" -c ").append(shQuote(innerCmd))
        }

        return ProcessBuilder(suBin, "-mm", "-c", outerScript).apply {
            redirectErrorStream(true)
            directory(File(filesDir))
        }
    }

    fun stopByRunId(runId: String?) {
        if (runId.isNullOrBlank() || !runId.matches(Regex("^[A-Za-z0-9-]{1,128}$"))) return
        val suBin = cachedSuBin ?: SU_CANDIDATES.firstOrNull { File(it).exists() } ?: return
        try {
            val cmd = buildString {
                append("PIDS=''; ")
                append("for p in /proc/[0-9]*; do ")
                append("if grep -qa 'VSCODROID_SERVER_RUN_ID=").append(runId).append("' \"${'$'}p/environ\" 2>/dev/null; then ")
                append("PIDS=\"${'$'}PIDS ${'$'}{p##*/}\"; fi; done; ")
                append("if [ -n \"${'$'}PIDS\" ]; then ")
                append("kill -TERM ${'$'}PIDS 2>/dev/null || true; ")
                append("sleep 0.4; ")
                append("kill -KILL ${'$'}PIDS 2>/dev/null || true; ")
                append("fi; true")
            }
            ProcessBuilder(suBin, "-mm", "-c", cmd).start().waitFor()
        } catch (_: Exception) {
        }
    }

    private fun shQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"
}
