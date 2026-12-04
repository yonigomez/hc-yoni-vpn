package com.hcyoni.vpn.data

import android.content.Context
import android.content.Intent
import android.os.Process
import com.hcyoni.vpn.model.LogEntry
import com.hcyoni.vpn.model.LogLevel
import com.hcyoni.vpn.model.TrafficStats
import com.hcyoni.vpn.model.VpnState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object VpnStateBus {
    const val ACTION_IPC_UPDATE = "com.hcyoni.vpn.ACTION_IPC_UPDATE"
    const val EXTRA_LOGS_CHANGED = "logs_changed"

    private const val MAX_LOGS = 200
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val diskLock = Any()
    private val logIoExecutor = Executors.newSingleThreadExecutor()
    private val logWriteQueued = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var isServiceHost: Boolean = false

    @Volatile
    private var lastLogsStamp: String = ""

    private val _state = MutableStateFlow(VpnState.DISCONNECTED)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private val _statusMessage = MutableStateFlow("Listo para conectar")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _stats = MutableStateFlow(TrafficStats())
    val stats: StateFlow<TrafficStats> = _stats.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _serverBanner = MutableStateFlow<String?>(null)
    val serverBanner: StateFlow<String?> = _serverBanner.asStateFlow()

    private val _connectedServerId = MutableStateFlow("")
    val connectedServerId: StateFlow<String> = _connectedServerId.asStateFlow()

    private val _connectedProfileName = MutableStateFlow("")
    val connectedProfileName: StateFlow<String> = _connectedProfileName.asStateFlow()

    fun initAsService(context: Context) {
        appContext = context.applicationContext
        isServiceHost = true
    }

    fun attachUiContext(context: Context) {
        appContext = context.applicationContext
    }

    fun setUiVisible(context: Context, visible: Boolean) {
        val ctx = context.applicationContext
        appContext = ctx
        synchronized(diskLock) {
            try {
                File(ctx.filesDir, "ui_visible.flag").writeText(if (visible) "1" else "0", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
    }

    fun isUiVisible(context: Context): Boolean {
        val f = File(context.applicationContext.filesDir, "ui_visible.flag")
        return synchronized(diskLock) {
            try {
                f.exists() && f.readText(Charsets.UTF_8).trim() == "1"
            } catch (_: Exception) {
                false
            }
        }
    }

    fun updateConnectionMeta(serverId: String, profileName: String) {
        _connectedServerId.value = serverId
        _connectedProfileName.value = profileName
        if (isServiceHost) {
            persistStateSnapshotAndNotify(logsChanged = false, sendBroadcast = true)
        }
    }

    fun updateState(newState: VpnState, message: String) {
        _state.value = newState
        _statusMessage.value = message
        if (!newState.isActiveTunnel()) {
            _connectedServerId.value = ""
            _connectedProfileName.value = ""
        }
        if (isServiceHost) {
            persistStateSnapshotAndNotify(logsChanged = false, sendBroadcast = true)
        }
    }

    fun updateStats(newStats: TrafficStats, persistAndBroadcast: Boolean = true) {
        _stats.value = newStats
        if (isServiceHost && persistAndBroadcast) {
            persistStateSnapshotAndNotify(logsChanged = false, sendBroadcast = true)
        }
    }

    fun resetStats() {
        _stats.value = TrafficStats()
        if (isServiceHost) {
            persistStateSnapshotAndNotify(logsChanged = false, sendBroadcast = true)
        }
    }

    fun setServerBanner(banner: String?) {
        _serverBanner.value = banner?.trim()?.takeIf { it.isNotEmpty() }
    }

    @Synchronized
    fun log(tag: String, message: String, level: LogLevel = LogLevel.INFO) {
        appendEntry(tag, message, level, isHtmlBanner = false)
    }

    @Synchronized
    fun logHtmlBanner(tag: String, htmlMessage: String) {
        appendEntry(tag, htmlMessage, LogLevel.SUCCESS, isHtmlBanner = true)
    }

    private fun appendEntry(tag: String, message: String, level: LogLevel, isHtmlBanner: Boolean) {
        val now = synchronized(timeFormat) { timeFormat.format(Date()) }
        val entry = LogEntry(
            timestamp = now,
            tag = tag,
            message = message,
            level = level,
            isHtmlBanner = isHtmlBanner
        )
        val current = _logs.value
        val updated = if (current.size >= MAX_LOGS) {
            current.drop(current.size - MAX_LOGS + 1) + entry
        } else {
            current + entry
        }
        _logs.value = updated
        if (isServiceHost) {
            scheduleAsyncLogFlush()
        }
    }

    private fun scheduleAsyncLogFlush() {
        if (!logWriteQueued.compareAndSet(false, true)) return
        logIoExecutor.execute {
            try {
                Thread.sleep(60)
            } catch (_: InterruptedException) {
            }
            logWriteQueued.set(false)
            val snapshot = synchronized(this@VpnStateBus) { _logs.value.toList() }
            persistLogsSnapshot(snapshot)
            val ctx = appContext
            if (ctx == null || isUiVisible(ctx)) {
                sendIpcBroadcast(logsChanged = true)
            }
        }
    }

    @Synchronized
    fun clearLogs() {
        _logs.value = emptyList()
        lastLogsStamp = ""
        val ctx = appContext ?: return
        synchronized(diskLock) {
            try {
                File(ctx.filesDir, "vpn_logs_snapshot.json").writeText("[]", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        if (isServiceHost) {
            persistStateSnapshotAndNotify(logsChanged = true, sendBroadcast = true)
        }
    }

    fun syncFromDisk(context: Context, onlyLogs: Boolean = false) {
        val ctx = context.applicationContext
        appContext = ctx
        syncLogsFromDiskIfChanged(ctx)
        if (onlyLogs) return

        val stateFile = File(ctx.filesDir, "vpn_state_snapshot.json")
        val raw = synchronized(diskLock) {
            if (stateFile.exists()) {
                try {
                    stateFile.readText(Charsets.UTF_8)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
        } ?: return

        try {
            val obj = JSONObject(raw)
            val pid = obj.optInt("pid", -1)
            val stName = obj.optString("state", VpnState.DISCONNECTED.name)
            val st = VpnState.entries.firstOrNull { it.name == stName } ?: VpnState.DISCONNECTED
            val msg = obj.optString("message", "Listo para conectar")

            if (st.isActiveTunnel() && !isServiceProcessAlive(ctx, pid)) {
                _state.value = VpnState.DISCONNECTED
                _statusMessage.value = "Desconectado"
                _stats.value = TrafficStats()
                _connectedServerId.value = ""
                _connectedProfileName.value = ""
                return
            }

            _state.value = st
            _statusMessage.value = msg
            _connectedServerId.value = obj.optString("serverId", "")
            _connectedProfileName.value = obj.optString("profileName", "")
            _stats.value = TrafficStats(
                txBytes = obj.optLong("txBytes", 0L),
                rxBytes = obj.optLong("rxBytes", 0L),
                txRateBps = obj.optLong("txRateBps", 0L),
                rxRateBps = obj.optLong("rxRateBps", 0L),
                connectedSinceMs = obj.optLong("connectedSinceMs", 0L)
            )
        } catch (_: Exception) {
        }
    }

    private fun syncLogsFromDiskIfChanged(ctx: Context) {
        val logsFile = File(ctx.filesDir, "vpn_logs_snapshot.json")
        val raw = synchronized(diskLock) {
            if (!logsFile.exists()) return
            val stamp = "${logsFile.lastModified()}:${logsFile.length()}"
            if (stamp == lastLogsStamp) return
            try {
                val content = logsFile.readText(Charsets.UTF_8)
                lastLogsStamp = stamp
                content
            } catch (_: Exception) {
                null
            }
        } ?: return

        try {
            val arr = JSONArray(raw)
            val list = ArrayList<LogEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val lvlName = o.optString("level", LogLevel.INFO.name)
                val lvl = LogLevel.entries.firstOrNull { it.name == lvlName } ?: LogLevel.INFO
                list.add(
                    LogEntry(
                        timestamp = o.optString("ts", ""),
                        tag = o.optString("tag", ""),
                        message = o.optString("msg", ""),
                        level = lvl,
                        isHtmlBanner = o.optBoolean("html", false)
                    )
                )
            }
            _logs.value = list
        } catch (_: Exception) {
        }
    }

    private fun persistStateSnapshotAndNotify(logsChanged: Boolean, sendBroadcast: Boolean) {
        val ctx = appContext ?: return
        val st = _state.value
        val msg = _statusMessage.value
        val s = _stats.value
        val srvId = _connectedServerId.value
        val srvName = _connectedProfileName.value

        val obj = JSONObject().apply {
            put("pid", Process.myPid())
            put("state", st.name)
            put("message", msg)
            put("serverId", srvId)
            put("profileName", srvName)
            put("txBytes", s.txBytes)
            put("rxBytes", s.rxBytes)
            put("txRateBps", s.txRateBps)
            put("rxRateBps", s.rxRateBps)
            put("connectedSinceMs", s.connectedSinceMs)
        }

        val target = File(ctx.filesDir, "vpn_state_snapshot.json")
        synchronized(diskLock) {
            try {
                val tmp = File(ctx.filesDir, "vpn_state_snapshot.json.tmp")
                tmp.writeText(obj.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(obj.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }

        if (sendBroadcast) {
            sendIpcBroadcast(logsChanged)
        }
    }

    private fun sendIpcBroadcast(logsChanged: Boolean) {
        val ctx = appContext ?: return
        try {
            val intent = Intent(ACTION_IPC_UPDATE).apply {
                setPackage(ctx.packageName)
                putExtra(EXTRA_LOGS_CHANGED, logsChanged)
            }
            ctx.sendBroadcast(intent)
        } catch (_: Exception) {
        }
    }

    private fun persistLogsSnapshot(entries: List<LogEntry>) {
        val ctx = appContext ?: return
        val arr = JSONArray()
        for (e in entries) {
            val o = JSONObject().apply {
                put("ts", e.timestamp)
                put("tag", e.tag)
                put("msg", e.message)
                put("level", e.level.name)
                put("html", e.isHtmlBanner)
            }
            arr.put(o)
        }
        val target = File(ctx.filesDir, "vpn_logs_snapshot.json")
        synchronized(diskLock) {
            try {
                val tmp = File(ctx.filesDir, "vpn_logs_snapshot.json.tmp")
                tmp.writeText(arr.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(arr.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun isServiceProcessAlive(context: Context, pid: Int): Boolean {
        if (pid <= 0) return false
        return try {
            val f = File("/proc/$pid/cmdline")
            f.exists() && f.readText(Charsets.UTF_8).contains(context.packageName)
        } catch (_: Exception) {
            false
        }
    }
}
