package com.tvcam.overlay.go2rtc

import android.content.Context
import com.tvcam.overlay.data.Go2RtcClient
import com.tvcam.overlay.util.NetworkUtils
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.ArrayDeque

class BuiltinGo2RtcManager(private val context: Context) {

    private val workDir = File(context.filesDir, "go2rtc").apply { mkdirs() }
    private val configFile = File(workDir, "go2rtc.yaml")
    private val binaryFile = File(context.applicationInfo.nativeLibraryDir, "libgo2rtc.so")

    private val lock = Any()
    private val logLines = ArrayDeque<String>(MAX_LOG_LINES)
    @Volatile
    private var process: Process? = null

    fun isBinaryAvailable(): Boolean = binaryFile.exists() && binaryFile.canExecute()

    fun isRunning(): Boolean {
        val p = process ?: return false
        return try {
            p.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    fun getConfigYaml(): String {
        ensureDefaultConfig()
        return configFile.readText(Charsets.UTF_8)
    }

    fun saveConfigYaml(yaml: String) {
        synchronized(lock) {
            configFile.writeText(yaml, Charsets.UTF_8)
        }
    }

    fun getLogs(): List<String> {
        synchronized(logLines) {
            return logLines.toList()
        }
    }

    fun start(): Result<Unit> {
        synchronized(lock) {
            if (isRunning()) return Result.success(Unit)
            if (!binaryFile.exists()) {
                return Result.failure(
                    IllegalStateException("未找到内置 go2rtc 二进制 (${binaryFile.absolutePath})")
                )
            }
            ensureDefaultConfig()

            return runCatching {
                val pb = ProcessBuilder(
                    binaryFile.absolutePath,
                    "-config",
                    configFile.absolutePath
                )
                pb.directory(workDir)
                pb.redirectErrorStream(true)
                val env = pb.environment()
                env["HOME"] = workDir.absolutePath
                env["TMPDIR"] = context.cacheDir.absolutePath
                env["SSL_CERT_DIR"] = "/system/etc/security/cacerts:/apex/com.android.conscrypt/cacerts"
                val dnsList = NetworkUtils.getActiveDnsServers(context)
                env["TVCAM_DNS"] = if (dnsList.isNotEmpty()) {
                    dnsList.joinToString(",")
                } else {
                    "223.5.5.5,114.114.114.114"
                }

                appendLog("[manager] starting libgo2rtc.so with DNS=${env["TVCAM_DNS"]}")
                val p = pb.start()
                process = p
                startLogReader(p)
            }
        }
    }

    fun waitUntilHealthy(timeoutMs: Long = 4000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isRunning()) return false
            if (Go2RtcClient.checkHealth(BUILTIN_BASE_URL)) return true
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return Go2RtcClient.checkHealth(BUILTIN_BASE_URL)
    }

    fun stop() {
        synchronized(lock) {
            val p = process ?: return
            process = null
            appendLog("[manager] stopping libgo2rtc.so")
            try {
                p.destroy()
            } catch (_: Exception) {
            }
        }
    }

    fun restart(): Result<Unit> {
        stop()
        try {
            Thread.sleep(250)
        } catch (_: InterruptedException) {
        }
        return start()
    }

    private fun ensureDefaultConfig() {
        if (!configFile.exists()) {
            configFile.writeText(DEFAULT_YAML, Charsets.UTF_8)
        }
    }

    private fun startLogReader(p: Process) {
        val t = Thread {
            try {
                BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        appendLog(line!!)
                    }
                }
            } catch (_: Exception) {
            } finally {
                appendLog("[manager] go2rtc process exited")
            }
        }
        t.name = "go2rtc-log-reader"
        t.isDaemon = true
        t.start()
    }

    private fun appendLog(line: String) {
        synchronized(logLines) {
            if (logLines.size >= MAX_LOG_LINES) {
                logLines.removeFirst()
            }
            logLines.addLast(line)
        }
    }

    companion object {
        const val BUILTIN_HTTP_PORT = 1984
        const val BUILTIN_RTSP_PORT = 8554
        const val BUILTIN_BASE_URL = "http://127.0.0.1:$BUILTIN_HTTP_PORT"
        private const val MAX_LOG_LINES = 120

        private val DEFAULT_YAML = """
            api:
              listen: ":$BUILTIN_HTTP_PORT"
              origin: "*"

            rtsp:
              listen: ":$BUILTIN_RTSP_PORT"

            log:
              level: info

            streams: {}
        """.trimIndent() + "\n"
    }
}
