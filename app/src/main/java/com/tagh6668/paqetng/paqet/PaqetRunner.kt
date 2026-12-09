package com.tagh6668.paqetng.paqet

import android.content.Context
import android.os.Build
import com.tagh6668.paqetng.data.AppLogBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Extracts the paqet binary from assets, checks root, and runs/stops paqet with a given config path.
 * Captures paqet stdout/stderr into [logBuffer] when provided.
 */
class PaqetRunner(
    private val context: Context,
    private val logBuffer: AppLogBuffer? = null
) {

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _rootAvailable = MutableStateFlow<Boolean?>(null)
    val rootAvailable: StateFlow<Boolean?> = _rootAvailable.asStateFlow()

    private var process: Process? = null

    /** When true, process exit is due to [stop()]; do not treat as crash. */
    @Volatile
    private var stopRequested = false

    /** Last config used for start; kept so we can restart on crash. Cleared on [stop()]. */
    private var lastConfigYaml: String? = null
    private var lastSessionSummary: String? = null

    /** Server port for anti-RST iptables rule; cleared on [stop()]. */
    @Volatile
    private var lastRawPort: Int? = null

    val activeAntiRstPort: Int?
        get() = lastRawPort

    @Volatile
    var lastStartError: String? = null
        private set

    private val startMutex = Any()
    private val stateLock = Any()
    private val fwLock = Any()
    private val binaryLock = Any()
    private val testAntiRstRefs = mutableMapOf<Int, Int>()
    private val sessionGen = AtomicLong(0L)
    @Volatile
    private var paqetPid: Int? = null

    /**
     * Serial executor for asynchronous firewall cleanup on stop().
     */
    private val fwExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "paqet-fw").apply { isDaemon = true }
    }

    /**
     * Installs iptables rules that drop kernel-generated TCP RST packets
     * for [port]: the kernel sees paqet's raw SYN-ACKs as unsolicited and
     * RSTs them, killing raw-TCP connections (especially on IPv4).
     * Installed in both filter and mangle tables with -w 5 to avoid lock contention
     * with Android netd during boot/reboot.
     */
    fun installAntiRstRuleBlocking(port: Int) {
        synchronized(fwLock) {
            val cmd4 = "{ iptables -w 5 -t filter -C OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || iptables -w 5 -t filter -I OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP; } && " +
                "{ iptables -w 5 -t mangle -C OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || iptables -w 5 -t mangle -I OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP; }"
            val cmd6 = "{ ip6tables -w 5 -t filter -C OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || ip6tables -w 5 -t filter -I OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP; } && " +
                "{ ip6tables -w 5 -t mangle -C OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || ip6tables -w 5 -t mangle -I OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP; }"

            val res4 = runSuBlocking(cmd4, tag = "anti-rst v4 install (port=$port)", timeoutSeconds = 6)
            val res6 = runSuBlocking(cmd6, tag = "anti-rst v6 install (port=$port)", timeoutSeconds = 6)
            if (res4 == null) {
                android.util.Log.e("PaqetRunner", "anti-rst IPv4 install FAILED port=$port — RST storm will kill raw-TCP! Check root / iptables.")
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "anti-rst IPv4 install FAILED port=$port — no protection! Check root/iptables")
            } else if (res6 == null) {
                android.util.Log.w("PaqetRunner", "anti-rst IPv4 OK, IPv6 install FAILED port=$port")
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "anti-rst IPv4 SUCCESS, IPv6 FAILED port=$port")
            } else {
                android.util.Log.i("PaqetRunner", "anti-rst install SUCCESS port=$port")
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "anti-rst install SUCCESS port=$port (filter+mangle v4/v6)")
            }
        }
    }

    /** Removes the anti-RST iptables rule installed by [installAntiRstRuleBlocking] if no longer in use. */
    fun removeAntiRstRuleBlocking(port: Int) {
        synchronized(fwLock) {
            if (lastRawPort == port || (testAntiRstRefs[port] ?: 0) > 0) {
                return
            }
            val cmd = "iptables -w 5 -t filter -D OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || true ; " +
                "iptables -w 5 -t mangle -D OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || true ; " +
                "ip6tables -w 5 -t filter -D OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || true ; " +
                "ip6tables -w 5 -t mangle -D OUTPUT -p tcp --dport $port --tcp-flags RST RST -j DROP 2>/dev/null || true"

            runSuBlocking(cmd, tag = "anti-rst remove (port=$port)", timeoutSeconds = 6)
        }
    }

    /** Acquires refcounted anti-RST protection for a delay-tester worker under [fwLock]. */
    fun acquireTestAntiRst(port: Int) {
        synchronized(fwLock) {
            val next = (testAntiRstRefs[port] ?: 0) + 1
            testAntiRstRefs[port] = next
            if (next == 1) {
                installAntiRstRuleBlocking(port)
            }
        }
    }

    /** Releases refcounted anti-RST protection for a delay-tester worker; skips removal if VPN uses [port]. */
    fun releaseTestAntiRst(port: Int) {
        synchronized(fwLock) {
            val cur = (testAntiRstRefs[port] ?: 1) - 1
            if (cur <= 0) {
                testAntiRstRefs.remove(port)
                if (lastRawPort != port) {
                    removeAntiRstRuleBlocking(port)
                }
            } else {
                testAntiRstRefs[port] = cur
            }
        }
    }

    /** Parse server port from generated YAML: server:\n  addr: "host:port" . Supports [ipv6]:port and bare ipv6. */
    fun parseServerPortFromYaml(yaml: String): Int? {
        val m = Regex("""(?m)^\s*server:\s*(?:\r?\n)\s*addr:\s*["']?([^"'\r\n]+)["']?""").find(yaml)
            ?: Regex("""(?m)^\s*addr:\s*["']?([^"'\r\n]+)["']?""").find(yaml)
            ?: return null
        val addr = m.groupValues[1].trim()
        if (addr.isEmpty()) return null
        return try {
            when {
                addr.startsWith("[") -> {
                    val close = addr.lastIndexOf(']')
                    if (close < 0) null else addr.substring(close + 1).trim().removePrefix(":").toIntOrNull()?.takeIf { it in 1..65535 }
                }
                else -> addr.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 }
            }
        } catch (_: Exception) { null }
    }

    /** Runs a root shell command on a background-safe blocking call; returns stdout or null. */
    private fun runSuBlocking(cmd: String, tag: String, timeoutSeconds: Long = 5): String? {
        return try {
            val p = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val outBuf = java.io.ByteArrayOutputStream()
            val readerThread = Thread {
                try {
                    p.inputStream.copyTo(outBuf)
                } catch (_: Exception) {}
            }
            readerThread.start()
            val exited = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            } else {
                val waiter = Thread { p.waitFor() }
                waiter.start()
                waiter.join(timeoutSeconds * 1000)
                !waiter.isAlive
            }
            if (!exited) {
                android.util.Log.w("PaqetRunner", "$tag timeout after ${timeoutSeconds}s cmd=$cmd")
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "$tag: TIMEOUT ${timeoutSeconds}s cmd=$cmd")
                try { p.destroyForcibly() } catch (_: Exception) { p.destroy() }
                readerThread.interrupt()
                return null
            }
            readerThread.join(500)
            val code = try { p.exitValue() } catch (_: Exception) { -1 }
            val out = outBuf.toString("UTF-8")
            if (code != 0) {
                android.util.Log.w("PaqetRunner", "$tag failed exit=$code out=${out.take(400)}")
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "$tag: FAILED exit=$code out=${out.take(400)}")
                p.destroy()
                return null
            }
            p.destroy()
            logBuffer?.append(AppLogBuffer.TAG_SESSION, "$tag: exit=true ${out.take(200)}")
            out
        } catch (e: Exception) {
            android.util.Log.w("PaqetRunner", "$tag exception", e)
            logBuffer?.append(AppLogBuffer.TAG_SESSION, "$tag failed: ${e.message} ${e.stackTraceToString().take(400)}")
            null
        }
    }

    /** Called when paqet exits unexpectedly (crash). Arguments are last config for restart. */
    var onCrashed: ((configYaml: String, sessionSummary: String?) -> Unit)? = null

    private val paqetDir: File
        get() = File(context.filesDir, "paqet").also { if (!it.exists()) it.mkdirs() }

    private val binaryFile: File
        get() = File(paqetDir, "paqet")

    /**
     * Asset path for the paqet binary: ABI-specific (e.g. arm64-v8a/paqet) if built by buildPaqet, else "paqet".
     */
    private fun getPaqetAssetPath(): String {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: return ASSET_BINARY_NAME
        val abiPath = "$abi/$ASSET_BINARY_NAME"
        return try {
            context.assets.open(abiPath).close()
            abiPath
        } catch (_: IOException) {
            ASSET_BINARY_NAME
        }
    }

    /**
     * Copies the paqet binary from assets to app filesDir and makes it executable.
     * Prefers ABI-specific asset (arm64-v8a/paqet, armeabi-v7a/paqet) when built from submodule; else uses "paqet".
     * Always ensures the on-disk binary matches the APK asset (fixes stale binary after APK update).
     * Uses streaming SHA-256 compare to avoid 16 MB allocation on Main thread (Bug #4).
     */
    fun ensureBinary(): Boolean = synchronized(binaryLock) {
        try {
            val assetPath = getPaqetAssetPath()
            if (!binaryFile.exists() || !binaryFile.canExecute()) {
                copyAssetToFile(assetPath, binaryFile)
                return true
            }
            // Size check via AssetFileDescriptor when available
            val assetLen = try { context.assets.openFd(assetPath).use { it.length } } catch (_: Exception) { -1L }
            if (assetLen != -1L && binaryFile.length() != assetLen) {
                copyAssetToFile(assetPath, binaryFile)
                return true
            }
            // Streaming digest compare
            val assetDigest = sha256OfAsset(assetPath)
            val fileDigest = sha256OfFile(binaryFile)
            if (assetDigest != null && fileDigest != null && assetDigest.contentEquals(fileDigest)) {
                return true
            }
            if (assetLen == -1L) {
                if (assetDigest == null || fileDigest == null) {
                    copyAssetToFile(assetPath, binaryFile)
                    return true
                }
            }
            copyAssetToFile(assetPath, binaryFile)
            true
        } catch (e: Exception) {
            android.util.Log.e("PaqetRunner", "ensureBinary failed: ${e.message}", e)
            logBuffer?.append(AppLogBuffer.TAG_SESSION, "ensureBinary FAILED: ${e.message}")
            false
        }
    }

    private fun copyAssetToFile(assetPath: String, dst: File) {
        val parent = dst.parentFile ?: paqetDir
        parent.mkdirs()
        // Write to sibling temp file and rename atomically so an active process executing the
        // old binary inode never causes ETXTBSY (Text file busy).
        val tmp = File(parent, "${dst.name}.tmp.${android.os.Process.myPid()}")
        try {
            context.assets.open(assetPath).use { input ->
                tmp.outputStream().use { out -> input.copyTo(out) }
            }
            tmp.setExecutable(true, false)
            if (!tmp.renameTo(dst)) {
                dst.delete()
                if (!tmp.renameTo(dst)) {
                    throw IOException("Failed to move ${tmp.absolutePath} to ${dst.absolutePath}")
                }
            }
            dst.setExecutable(true, false)
        } finally {
            if (tmp.exists()) {
                try { tmp.delete() } catch (_: Exception) {}
            }
        }
    }

    private fun sha256OfAsset(assetPath: String): ByteArray? = try {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        context.assets.open(assetPath).use { ins ->
            val buf = ByteArray(8192)
            var n: Int
            while (ins.read(buf).also { n = it } != -1) md.update(buf, 0, n)
        }
        md.digest()
    } catch (_: Exception) { null }

    private fun sha256OfFile(file: File): ByteArray? = try {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(8192)
            var n: Int
            while (ins.read(buf).also { n = it } != -1) md.update(buf, 0, n)
        }
        md.digest()
    } catch (_: Exception) { null }

    /**
     * Checks whether root (su) is available. Runs on a background thread; result via [rootAvailable].
     */
    fun checkRoot() {
        Thread {
            val available = isRootAvailableBlocking()
            _rootAvailable.value = available
        }.start()
    }

    /**
     * Blocking check: runs `su -c "id"` and returns true only if it completes with exit code 0.
     */
    fun isRootAvailableBlocking(): Boolean {
        return try {
            val p = ProcessBuilder("su", "-c", "id")
                .redirectErrorStream(true)
                .start()
            val reader = Thread { try { p.inputStream.readBytes() } catch (_: Exception) {} }.apply { isDaemon = true; start() }
            val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.waitFor(5, TimeUnit.SECONDS)
            } else {
                var ok = false
                val thread = Thread { ok = p.waitFor() == 0 }
                thread.start()
                thread.join(5000)
                ok
            }
            reader.join(200)
            val exitOk = completed && try { p.exitValue() == 0 } catch (_: Exception) { false }
            p.destroy()
            exitOk
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Kills any running main paqet binary process (e.g. orphaned from a previous run).
     * Uses exact `pgrep -x paqet` + /proc/<pid>/cmdline matching config_run.yaml so it never
     * self-kills `sh`/`su` and never kills isolated RealDelayTester processes.
     */
    private fun killAnyExistingPaqetBlocking(knownPid: Int? = null) {
        if (!binaryFile.exists() && knownPid == null) return
        try {
            val pidPart = if (knownPid != null) "kill -9 $knownPid 2>/dev/null || true; " else ""
            val cmd = pidPart +
                "for p in \$(pgrep -x paqet 2>/dev/null); do " +
                "case \"\$(tr '\\0' ' ' < /proc/\$p/cmdline 2>/dev/null)\" in " +
                "*config_run.yaml*) kill -9 \"\$p\" 2>/dev/null ;; " +
                "esac; done; true"
            val p = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val reader = Thread { try { p.inputStream.readBytes() } catch (_: Exception) {} }.apply { isDaemon = true; start() }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                p.waitFor(3, TimeUnit.SECONDS)
            } else {
                val thread = Thread { p.waitFor() }
                thread.start()
                thread.join(3000)
            }
            reader.join(200)
            p.destroy()
            Thread.sleep(150)
        } catch (_: Exception) {
            // ignore
        }
    }

    private var outputReaderThread: Thread? = null

    /**
     * Writes [configYaml] to a file and starts paqet as root with that config.
     * @param configYaml full YAML content for paqet client
     * @param sessionSummary optional one-line summary to log (e.g. server, interface, router MAC)
     * @return true if the process was started (root + binary available)
     */
    fun startWithYaml(configYaml: String, sessionSummary: String? = null, serverPort: Int? = null): Boolean {
        synchronized(startMutex) {
            lastStartError = null
            if (!ensureBinary()) {
                lastStartError = "Failed to extract paqet binary."
                return false
            }
            if (!isRootAvailableBlocking()) {
                lastStartError = "Failed to start paqet core. Please check root access."
                return false
            }
            val newPort = serverPort ?: parseServerPortFromYaml(configYaml)
            val myGen = sessionGen.incrementAndGet()
            val prevPort: Int?
            val oldProc: Process?
            val oldPid: Int?
            synchronized(stateLock) {
                stopRequested = true
                prevPort = lastRawPort
                lastRawPort = newPort
                oldProc = process
                oldPid = paqetPid
                process = null
                paqetPid = null
                lastConfigYaml = configYaml
                lastSessionSummary = sessionSummary
            }

            if (oldProc != null) {
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "=== paqet restart ===")
                try { oldProc.destroy() } catch (_: Exception) {}
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) oldProc.waitFor(1, TimeUnit.SECONDS)
                    else { val t = Thread { oldProc.waitFor() }; t.start(); t.join(1000) }
                } catch (_: Exception) {}
                try { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) oldProc.destroyForcibly() } catch (_: Exception) {}
            }
            outputReaderThread?.join(500)
            outputReaderThread = null
            killAnyExistingPaqetBlocking(oldPid)

            if (sessionGen.get() != myGen) {
                lastStartError = "Connection cancelled."
                synchronized(stateLock) { if (process == null) _isRunning.value = false }
                return false
            }

            if (prevPort != null && prevPort != newPort) {
                removeAntiRstRuleBlocking(prevPort)
            }

            // Install anti-RST iptables rule synchronously BEFORE starting the paqet process!
            // This is critical: if paqet starts before the rule is active, the first inbound
            // SYN-ACK triggers an immediate kernel TCP RST that destroys raw-TCP connections (IPv4).
            if (newPort != null) {
                installAntiRstRuleBlocking(newPort)
            } else {
                android.util.Log.e("PaqetRunner", "parseServerPortFromYaml returned null — anti-RST NOT installed! yaml preview=${configYaml.take(800)}")
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "anti-rst SKIP: could not parse server port from YAML — RST protection disabled! preview=${configYaml.take(400)}")
            }

            if (sessionGen.get() != myGen) {
                lastStartError = "Connection cancelled."
                synchronized(stateLock) { if (process == null) _isRunning.value = false }
                if (newPort != null) fwExecutor.execute { removeAntiRstRuleBlocking(newPort) }
                return false
            }

            val configFile = File(paqetDir, "config_run.yaml")
            return try {
                configFile.writeText(configYaml)
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "=== paqet start ===")
                sessionSummary?.let { logBuffer?.append(AppLogBuffer.TAG_SESSION, it) }
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "config: $configFile")
                val binaryPath = binaryFile.absolutePath
                val configPath = configFile.absolutePath
                val command = "$binaryPath run -c $configPath"
                logBuffer?.append(AppLogBuffer.TAG_PAQET, "command: $command")
                val newProc = ProcessBuilder("su", "-c", "echo \$\$; exec $command")
                    .directory(paqetDir)
                    .redirectErrorStream(true)
                    .start()
                var aborted = false
                synchronized(stateLock) {
                    if (sessionGen.get() != myGen) {
                        aborted = true
                    } else {
                        process = newProc
                        stopRequested = false
                        _isRunning.value = true
                    }
                }
                if (aborted) {
                    try { newProc.destroyForcibly() } catch (_: Exception) { newProc.destroy() }
                    killAnyExistingPaqetBlocking()
                    lastStartError = "Connection cancelled."
                    synchronized(stateLock) { if (process == null) _isRunning.value = false }
                    if (newPort != null) fwExecutor.execute { removeAntiRstRuleBlocking(newPort) }
                    return false
                }
                outputReaderThread = Thread {
                    try {
                        BufferedReader(InputStreamReader(newProc.inputStream)).use { br ->
                            var firstLine = true
                            while (true) {
                                val line = br.readLine() ?: break
                                if (firstLine) {
                                    firstLine = false
                                    val parsed = line.trim().toIntOrNull()
                                    if (parsed != null) {
                                        synchronized(stateLock) {
                                            if (process === newProc && sessionGen.get() == myGen) {
                                                paqetPid = parsed
                                            }
                                        }
                                        continue
                                    }
                                }
                                logBuffer?.append(AppLogBuffer.TAG_PAQET, line)
                            }
                        }
                        logBuffer?.append(AppLogBuffer.TAG_PAQET, "process exited")
                    } catch (_: IOException) {
                        logBuffer?.append(AppLogBuffer.TAG_PAQET, "process exited")
                    }
                }.apply { isDaemon = true; start() }
                Thread {
                    val exitCode = newProc.waitFor()
                    var crashedYaml: String? = null
                    var crashedSummary: String? = null
                    synchronized(stateLock) {
                        if (process === newProc && sessionGen.get() == myGen) {
                            _isRunning.value = false
                            process = null
                            paqetPid = null
                            if (!stopRequested) {
                                crashedYaml = lastConfigYaml
                                crashedSummary = lastSessionSummary
                            }
                        }
                    }
                    if (crashedYaml != null) {
                        logBuffer?.append(AppLogBuffer.TAG_SESSION, "paqet exited unexpectedly (exitCode=$exitCode); will attempt restart if enabled")
                        onCrashed?.invoke(crashedYaml!!, crashedSummary)
                    }
                }.start()
                true
            } catch (e: Exception) {
                lastStartError = "Failed to start paqet: ${e.message}"
                logBuffer?.append(AppLogBuffer.TAG_SESSION, "start failed: ${e.message}")
                synchronized(stateLock) {
                    if (sessionGen.get() == myGen) {
                        _isRunning.value = false
                        process = null
                        paqetPid = null
                    }
                }
                false
            }
        }
    }

    /**
     * Stops and kills the running paqet process if any.
     * Sends destroy immediately; a background thread does wait, destroyForcibly, and killAnyExistingPaqet.
     * Clears stored config so we do not auto-restart after user disconnect.
     */
    fun stop() {
        val fwPort: Int?
        val p: Process?
        val pidToKill: Int?
        val myGen: Long
        synchronized(stateLock) {
            myGen = sessionGen.incrementAndGet()
            stopRequested = true
            lastConfigYaml = null
            lastSessionSummary = null
            fwPort = lastRawPort
            lastRawPort = null
            p = process
            pidToKill = paqetPid
            process = null
            paqetPid = null
            _isRunning.value = false
        }
        if (fwPort != null) fwExecutor.execute { removeAntiRstRuleBlocking(fwPort) }
        if (p != null) {
            logBuffer?.append(AppLogBuffer.TAG_SESSION, "=== paqet stop ===")
            p.destroy()
            Thread {
                val terminated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    p.waitFor(2, TimeUnit.SECONDS)
                } else {
                    val thread = Thread { p.waitFor() }
                    thread.start()
                    thread.join(2000)
                    !thread.isAlive
                }
                if (!terminated) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        p.destroyForcibly()
                    } else {
                        p.destroy()
                    }
                }
                outputReaderThread?.join(1000)
                val stillStopped = synchronized(stateLock) { sessionGen.get() == myGen && process == null }
                if (stillStopped) {
                    outputReaderThread = null
                    killAnyExistingPaqetBlocking(pidToKill)
                }
            }.start()
        } else {
            Thread {
                val stillStopped = synchronized(stateLock) { sessionGen.get() == myGen && process == null }
                if (stillStopped) {
                    killAnyExistingPaqetBlocking(pidToKill)
                }
            }.start()
        }
    }

    companion object {
        private const val ASSET_BINARY_NAME = "paqet"
    }
}
