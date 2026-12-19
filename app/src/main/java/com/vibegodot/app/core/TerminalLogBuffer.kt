package com.vibegodot.app.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TerminalLogBuffer {
    private const val MAX_LINES = 600
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Volatile
    private var logcatJob: Job? = null

    @Volatile
    private var logcatProcess: Process? = null

    fun append(message: String) {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val formatted = if (message.startsWith("[")) message else "[$stamp] $message"
        _lines.update { current ->
            val next = ArrayList<String>(current.size + 1)
            next.addAll(current)
            next.add(formatted)
            if (next.size > MAX_LINES) {
                next.subList(next.size - MAX_LINES, next.size).toList()
            } else {
                next
            }
        }
    }

    fun getTail(requestedLines: Int): List<String> {
        val count = requestedLines.coerceIn(1, MAX_LINES)
        val snapshot = _lines.value
        return if (snapshot.size <= count) snapshot else snapshot.takeLast(count)
    }

    fun clear() {
        _lines.value = emptyList()
    }

    fun startLogcatStream() {
        if (logcatJob?.isActive == true) return
        logcatJob = scope.launch {
            while (isActive) {
                try {
                    val process = ProcessBuilder(
                        "logcat",
                        "-T", "100",
                        "-v", "time",
                        "-s",
                        "godot:V",
                        "Godot:V",
                        "GodotActivity:V",
                        "GodotView:V",
                        "VibeGodot:V",
                        "AndroidRuntime:E"
                    )
                        .redirectErrorStream(true)
                        .start()
                    logcatProcess = process
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line: String?
                        while (isActive) {
                            line = reader.readLine() ?: break
                            if (line.isNotBlank() && !line.startsWith("--------- beginning of")) {
                                _lines.update { current ->
                                    val next = ArrayList<String>(current.size + 1)
                                    next.addAll(current)
                                    next.add(line)
                                    if (next.size > MAX_LINES) {
                                        next.subList(next.size - MAX_LINES, next.size).toList()
                                    } else {
                                        next
                                    }
                                }
                            }
                        }
                    }
                    process.waitFor()
                } catch (e: Exception) {
                    append("[Logcat] Stream restarted: ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    logcatProcess?.destroy()
                    logcatProcess = null
                }
                if (isActive) {
                    kotlinx.coroutines.delay(1500L)
                }
            }
        }
    }

    fun stopLogcatStream() {
        logcatJob?.cancel()
        logcatJob = null
        logcatProcess?.destroy()
        logcatProcess = null
    }
}
