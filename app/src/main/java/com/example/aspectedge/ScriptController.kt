package com.example.aspectedge

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors

object ScriptController {

    private const val STOP_DEBOUNCE_MS = 600L
    private const val DONE_MARKER = "__AE_DONE__"

    private data class VisibleSession(
        val key: String,
        val pkg: String,
        val token: IBinder?,
        val deathRecipient: IBinder.DeathRecipient?
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AspectEdge-RootExec").apply { isDaemon = true }
    }

    private val lock = Any()
    private val activeSessions = HashMap<String, VisibleSession>()
    private var screenReceiverRegistered = false
    private var appContext: Context? = null
    private var actionGen: Long = 0L

    @Volatile
    private var scriptActive = false

    @Volatile
    private var scriptsDeployed = false

    @Volatile
    private var rootProcess: Process? = null
    private var rootStdin: BufferedWriter? = null
    private var rootStdout: BufferedReader? = null

    private val delayedStopRunnable = Runnable {
        synchronized(lock) {
            if (!shouldBeActiveLocked()) {
                if (scriptActive) {
                    scriptActive = false
                    val gen = ++actionGen
                    submitScript(start = false, gen = gen)
                } else {
                    // 模块被 LMK 重建后内存态为 false，仍需清理磁盘残留状态
                    val gen = ++actionGen
                    submitResidueCleanup(gen = gen, onDone = null)
                }
            }
        }
    }

    fun isScriptActive(): Boolean = scriptActive

    fun activeVisiblePackages(): Set<String> = synchronized(lock) {
        activeSessions.values.mapTo(HashSet()) { it.pkg }
    }

    fun ensureInitialized(context: Context) {
        synchronized(lock) {
            val app = context.applicationContext ?: context
            appContext = app
            if (!screenReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                try {
                    app.registerReceiver(screenReceiver, filter)
                    screenReceiverRegistered = true
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun onAppVisibilityChanged(
        context: Context,
        pkg: String,
        pid: Int,
        visible: Boolean,
        token: IBinder?
    ) {
        ensureInitialized(context)
        val key = "$pkg:$pid"
        synchronized(lock) {
            if (visible) {
                val existing = activeSessions[key]
                // 若已有有效 Binder 令牌而本次回退通道无令牌，则保留旧令牌
                if (existing != null && token == null) {
                    reconcileLocked(immediateStop = false, triggerResidueCheck = false)
                    return
                }
                if (existing == null || existing.token !== token) {
                    unlinkQuietly(existing)
                    var recipient: IBinder.DeathRecipient? = null
                    if (token != null) {
                        recipient = IBinder.DeathRecipient { onProcessDied(key) }
                        try {
                            token.linkToDeath(recipient, 0)
                        } catch (_: Throwable) {
                            return
                        }
                    }
                    activeSessions[key] = VisibleSession(key, pkg, token, recipient)
                }
                reconcileLocked(immediateStop = false, triggerResidueCheck = false)
            } else {
                unlinkQuietly(activeSessions.remove(key))
                reconcileLocked(immediateStop = false, triggerResidueCheck = true)
            }
        }
    }

    private fun onProcessDied(key: String) {
        synchronized(lock) {
            val removed = activeSessions.remove(key) ?: return
            unlinkQuietly(removed)
            reconcileLocked(immediateStop = false, triggerResidueCheck = true)
        }
    }

    /** 开机自检或异常恢复：如检测到残留备份/PIDFILE 则自动还原 */
    fun cleanupResidueIfNeeded(context: Context, onDone: (() -> Unit)? = null) {
        ensureInitialized(context)
        val gen = synchronized(lock) {
            if (shouldBeActiveLocked() || scriptActive) {
                onDone?.let { cb -> mainHandler.post(cb) }
                return
            }
            ++actionGen
        }
        submitResidueCleanup(gen = gen, onDone = onDone)
    }

    fun manualStart(context: Context, onResult: ((Boolean) -> Unit)? = null) {
        ensureInitialized(context)
        mainHandler.removeCallbacks(delayedStopRunnable)
        val gen = synchronized(lock) { ++actionGen }
        exec.execute {
            val ok = runManagedScript(start = true)
            synchronized(lock) {
                if (gen == actionGen && ok) {
                    scriptActive = true
                }
            }
            onResult?.let { cb -> mainHandler.post { cb(ok) } }
        }
    }

    fun manualStop(context: Context, onResult: ((Boolean) -> Unit)? = null) {
        ensureInitialized(context)
        mainHandler.removeCallbacks(delayedStopRunnable)
        val gen = synchronized(lock) {
            for (s in activeSessions.values) unlinkQuietly(s)
            activeSessions.clear()
            scriptActive = false
            ++actionGen
        }
        exec.execute {
            val ok = runManagedScript(start = false)
            synchronized(lock) {
                if (gen == actionGen) {
                    scriptActive = false
                }
            }
            onResult?.let { cb -> mainHandler.post { cb(ok) } }
        }
    }

    fun checkRootAvailable(onResult: (Boolean) -> Unit) {
        exec.execute {
            val ok = runRawCommand("id -u") == "0"
            mainHandler.post { onResult(ok) }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            synchronized(lock) {
                when (action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        reconcileLocked(immediateStop = true, triggerResidueCheck = true)
                    }
                    Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> {
                        reconcileLocked(immediateStop = false, triggerResidueCheck = false)
                    }
                }
            }
        }
    }

    private fun shouldBeActiveLocked(): Boolean {
        if (activeSessions.isEmpty()) return false
        val ctx = appContext ?: return true
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isInteractive) return false
        val km = ctx.getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) return false
        return true
    }

    private fun reconcileLocked(immediateStop: Boolean, triggerResidueCheck: Boolean) {
        val wantActive = shouldBeActiveLocked()
        if (wantActive) {
            mainHandler.removeCallbacks(delayedStopRunnable)
            if (!scriptActive) {
                scriptActive = true
                val gen = ++actionGen
                submitScript(start = true, gen = gen)
            }
        } else {
            if (scriptActive) {
                mainHandler.removeCallbacks(delayedStopRunnable)
                if (immediateStop) {
                    scriptActive = false
                    val gen = ++actionGen
                    submitScript(start = false, gen = gen)
                } else {
                    mainHandler.postDelayed(delayedStopRunnable, STOP_DEBOUNCE_MS)
                }
            } else if (triggerResidueCheck) {
                mainHandler.removeCallbacks(delayedStopRunnable)
                if (immediateStop) {
                    val gen = ++actionGen
                    submitResidueCleanup(gen = gen, onDone = null)
                } else {
                    mainHandler.postDelayed(delayedStopRunnable, STOP_DEBOUNCE_MS)
                }
            }
        }
    }

    private fun submitScript(start: Boolean, gen: Long) {
        exec.execute {
            val skip = synchronized(lock) { gen != actionGen }
            if (skip) return@execute
            val ok = runManagedScript(start)
            if (start && !ok) {
                synchronized(lock) {
                    if (gen == actionGen) {
                        scriptActive = false
                    }
                }
            }
        }
    }

    private fun submitResidueCleanup(gen: Long, onDone: (() -> Unit)?) {
        exec.execute {
            val shouldSkip = synchronized(lock) {
                gen != actionGen || shouldBeActiveLocked() || scriptActive
            }
            if (!shouldSkip) {
                val hasResidue = execCommandStatus(
                    "[ -f ${OptimizedScripts.BACKUP_PATH} ] || [ -f ${OptimizedScripts.PIDFILE_PATH} ]"
                ) == 0
                if (hasResidue) {
                    val recheckSkip = synchronized(lock) {
                        gen != actionGen || shouldBeActiveLocked() || scriptActive
                    }
                    if (!recheckSkip) {
                        runManagedScript(start = false)
                    }
                }
            }
            onDone?.let { cb -> mainHandler.post(cb) }
        }
    }

    private fun unlinkQuietly(session: VisibleSession?) {
        if (session?.token != null && session.deathRecipient != null) {
            try {
                session.token.unlinkToDeath(session.deathRecipient, 0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun runManagedScript(start: Boolean): Boolean {
        if (!ensureScriptsDeployed()) return false
        val path = if (start) OptimizedScripts.START_PATH else OptimizedScripts.STOP_PATH
        return execCommandStatus("sh $path") == 0
    }

    private fun ensureScriptsDeployed(): Boolean {
        if (scriptsDeployed) {
            val exists = execCommandStatus(
                "[ -x ${OptimizedScripts.START_PATH} ] && [ -x ${OptimizedScripts.STOP_PATH} ]"
            ) == 0
            if (exists) return true
        }
        val startB64 = Base64.encodeToString(
            OptimizedScripts.START_SCRIPT.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val stopB64 = Base64.encodeToString(
            OptimizedScripts.STOP_SCRIPT.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val sTmp = "${OptimizedScripts.START_PATH}.tmp"
        val pTmp = "${OptimizedScripts.STOP_PATH}.tmp"
        // 原子写入并替换，防止落盘中断产生半截脚本
        val deployCmd = buildString {
            append("echo '$startB64' | base64 -d > $sTmp && ")
            append("echo '$stopB64' | base64 -d > $pTmp && ")
            append("chmod 700 $sTmp $pTmp && ")
            append("mv -f $sTmp ${OptimizedScripts.START_PATH} && ")
            append("mv -f $pTmp ${OptimizedScripts.STOP_PATH}")
        }
        val ok = execCommandStatus(deployCmd) == 0
        if (ok) scriptsDeployed = true
        return ok
    }

    private fun ensureShell(): Boolean {
        val p = rootProcess
        if (p != null && p.isAlive && rootStdin != null && rootStdout != null) {
            return true
        }
        closeShell()
        return try {
            val proc = ProcessBuilder("su")
                .redirectErrorStream(true)
                .start()
            rootProcess = proc
            rootStdin = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            rootStdout = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            true
        } catch (_: Throwable) {
            closeShell()
            false
        }
    }

    private fun closeShell() {
        try { rootStdin?.close() } catch (_: Throwable) {}
        try { rootStdout?.close() } catch (_: Throwable) {}
        try { rootProcess?.destroy() } catch (_: Throwable) {}
        rootStdin = null
        rootStdout = null
        rootProcess = null
    }

    private fun execCommandStatus(cmd: String): Int {
        repeat(2) {
            if (!ensureShell()) return -1
            try {
                val out = rootStdin ?: return -1
                val inp = rootStdout ?: return -1
                out.write(cmd)
                out.write("\necho $DONE_MARKER\$?\n")
                out.flush()
                while (true) {
                    val line = inp.readLine() ?: break
                    val idx = line.indexOf(DONE_MARKER)
                    if (idx >= 0) {
                        val codeStr = line.substring(idx + DONE_MARKER.length).trim()
                        return codeStr.toIntOrNull() ?: 0
                    }
                }
            } catch (_: Throwable) {
            }
            closeShell()
        }
        return -1
    }

    private fun runRawCommand(cmd: String): String? {
        repeat(2) {
            if (!ensureShell()) return null
            try {
                val out = rootStdin ?: return null
                val inp = rootStdout ?: return null
                out.write(cmd)
                out.write("\necho $DONE_MARKER\$?\n")
                out.flush()
                var lastLine: String? = null
                while (true) {
                    val line = inp.readLine() ?: break
                    val idx = line.indexOf(DONE_MARKER)
                    if (idx >= 0) {
                        return lastLine?.trim()
                    }
                    lastLine = line
                }
            } catch (_: Throwable) {
            }
            closeShell()
        }
        return null
    }
}
