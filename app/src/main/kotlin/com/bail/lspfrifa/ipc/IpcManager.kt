package com.bail.lspfrifa.ipc

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import com.bail.lspfrifa.FrameworkState
import com.bail.lspfrifa.R
import com.bail.lspfrifa.data.InjectHintStore
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import java.util.concurrent.ConcurrentHashMap

/**
 * 宿主全局管理单例：
 * 维护目标进程连接池，提供脚本推送、卸载、日志监听与存活探测，
 * 并联动 ScriptStore 完成脚本持久化与目标包开关。
 */
object IpcManager {
    private const val TAG = "LSPFRIFA-IpcManager"

    /**
     * 推送平面（F4/F9）的 extras 契约：键名必须与模块侧 `onHotReloading(param.getExtras())`
     * 的读取处严格一致（改动必须双端同步）。
     */
    const val PUSH_KEY_ACTION = "lspfrifa.action"
    const val PUSH_KEY_REV = "lspfrifa.rev"
    const val PUSH_ACTION_RELOAD = "reload"
    const val PUSH_ACTION_STOP = "stop"

    /** 本地化文案所需 Context（Application 阶段 [init] 注入）。 */
    @Volatile
    private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    /** 取已本地化文案；未 init 属异常时序，回退空串（不落中文硬编码）。 */
    private fun str(id: Int, vararg args: Any): String = appCtx?.getString(id, *args) ?: ""

    // 注册键（主进程=包名，子进程="pkg:proc"）-> IScriptExecutor
    private val activeTargets = ConcurrentHashMap<String, IScriptExecutor>()
    /** 每个进程键当前生效的死亡监听：重复 register 时先解绑上一条，否则 recipient 会随
     *  init 链（early/app/deferred 各建一个 TargetIpcServer）越积越多并被 BinderProxy 常驻持有。 */
    private val deathRecipients = ConcurrentHashMap<String, Pair<IBinder, IBinder.DeathRecipient>>()

    /**
     * 注册键：主进程 = 包名，子进程 = 完整进程名（`pkg:proc`）。
     * 多进程目标（微信/QQ 的 `:push` 等）每个进程都会各自握手，旧实现按包名做键会让后到的
     * 进程**静默覆盖**前一个（日志丢一半、热更只到一个进程，见 S4）。进程名缺失或不属于该包
     * （老版本模块 / 取不到进程名）时退回包名，行为与旧版一致。
     */
    private fun targetKey(packageName: String, processName: String?): String =
        if (processName != null && processName.startsWith("$packageName:")) processName else packageName

    /** 包 -> 其所有已注册进程键（包级 API 的聚合入口）。 */
    private fun keysOf(packageName: String): List<String> =
        activeTargets.keys.filter { it == packageName || it.startsWith("$packageName:") }

    // UI 日志监听回调列表
    private val logListeners = mutableListOf<(pkg: String, log: String) -> Unit>()

    private val logReceiverStub = object : ILogReceiver.Stub() {
        override fun onLog(packageName: String, message: String) {
            // 持久化：按包名+日期落盘（异步，不阻塞 IPC 回调），详情页未打开时日志也不丢
            LogStore.append(packageName, message)
            synchronized(logListeners) {
                logListeners.forEach { it.invoke(packageName, message) }
            }
        }
    }

    /**
     * 目标进程握手登记。
     * @param processName 目标进程名（模块侧 register_ipc extras `process_name`）；缺失则按主进程处理
     */
    fun registerTarget(packageName: String, binder: IBinder, processName: String? = null) {
        val executor = IScriptExecutor.Stub.asInterface(binder)
        val key = targetKey(packageName, processName)

        // 监听目标进程死亡（失效的 linkToDeath 会异步回调，此处兜底防御异常路径）
        val deathRecipient = object : IBinder.DeathRecipient {
            override fun binderDied() {
                Log.w(TAG, "[!] 目标进程已退出: $key")
                activeTargets.remove(key)
                deathRecipients.remove(key)
            }
        }
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (e: Exception) {
            Log.w(TAG, "[-] 绑定死亡监听失败（目标可能已死）: $key ${e.message}")
            return
        }

        // 先登记在线状态：registerLogReceiver 抛错时目标进程**已经**认为握手成功（它的
        // register_ipc 调用正常返回了），若这里不登记，宿主会把它当成离线直到进程重启。
        deathRecipients.put(key, binder to deathRecipient)?.let { (oldBinder, oldRecipient) ->
            runCatching { oldBinder.unlinkToDeath(oldRecipient, 0) }
        }
        activeTargets[key] = executor
        try {
            // 绑定宿主日志接收器
            executor.registerLogReceiver(logReceiverStub)
            Log.i(TAG, "[+] 目标进程注册成功: $key，当前在线进程数: ${activeTargets.size}")
        } catch (e: RemoteException) {
            // 日志通道失败：目标仍在，保留在线状态（脚本下发/热更可用），只是日志会缺
            Log.e(TAG, "[-] 注册日志通道失败（目标仍在线，仅日志不可用）: $key", e)
        }
    }

    /**
     * 包 -> 可下发的 executor：优先主进程，其次任一子进程（多进程目标的包级入口）。
     * 返回 null 表示该包当前无任何在线进程。
     */
    private fun executorOf(packageName: String): IScriptExecutor? =
        activeTargets[packageName] ?: keysOf(packageName).firstNotNullOfOrNull { activeTargets[it] }

    /**
     * 向指定目标进程下发并热加载 JS 脚本。
     * 无论目标是否在线，都先持久化，保证冷启动可恢复。
     */
    fun pushScript(packageName: String, scriptCode: String): ScriptStore.SaveResult {
        // D5/D15：尺寸超限在此已拒绝（远程写会静默丢，必须先拦）
        val saved = ScriptStore.saveScript(packageName, scriptCode)
        if (saved == ScriptStore.SaveResult.SIZE_EXCEEDED) return saved
        val key = keysOf(packageName).firstOrNull()
        if (key == null) {
            // 目标不在线：已保存等待冷启动注入（但框架未连接时目标也读不到）
            return if (saved == ScriptStore.SaveResult.OK) ScriptStore.SaveResult.LOCAL_ONLY else saved
        }
        return try {
            // X3：loadScript 返回 false = 引擎没起来或脚本编译/执行失败，绝不能报成功。
            // 引擎级失败没有更好的 SaveResult 语义，沿用 LOCAL_ONLY 文案（"已存本地、待下发"）：
            // 目标侧 report_load_failure 会另计失败并在达阀值后断闸。
            if (activeTargets[key]?.loadScript(scriptCode, InjectHintStore.isEnabled()) == false) {
                Log.w(TAG, "[-] 目标拒绝加载脚本（引擎或脚本失败）: $key")
                return if (saved == ScriptStore.SaveResult.OK) ScriptStore.SaveResult.LOCAL_ONLY else saved
            }
            saved
        } catch (e: RemoteException) {
            activeTargets.remove(key)
            saved
        }
    }

    /** 仅持久化脚本，不主动推送（例如编辑器自动保存）。 */
    fun saveScript(packageName: String, scriptCode: String): ScriptStore.SaveResult =
        ScriptStore.saveScript(packageName, scriptCode)

    /** D7：导入前备份当前脚本（返回备份键；无脚本则不备份）。 */
    fun backupScript(packageName: String, scriptCode: String?): String? =
        ScriptStore.backupScript(packageName, scriptCode)

    /** D7：撤销最近一次导入。 */
    fun undoImport(packageName: String): Boolean = ScriptStore.undoImport(packageName)

    /** D12：当前失败计数。 */
    fun failCount(packageName: String): Int = ScriptStore.failCount(packageName)

    /** D12：闸是否断着（UI 展示 + 决定是否允许再次注入）。 */
    fun isCircuitOpen(packageName: String): Boolean = ScriptStore.isCircuitOpen(packageName)

    /** D12：用户手动合闸（清计数 + 允许重试）。 */
    fun closeCircuit(packageName: String) = ScriptStore.closeCircuit(packageName)

    /**
     * D12：目标侧上报的加载失败。达到阀值即断闸。
     *
     * 为何在宿主侧做：目标进程的 remote prefs 是只读的，它无法自断；
     * 而闸必须写进 remote prefs 才能被下一次启动读到 —— 宿主是唯一有写权限的一方。
     */
    fun reportLoadFailure(packageName: String, src: String) {
        val n = ScriptStore.bumpFailCount(packageName)
        Log.w(TAG, "脚本加载失败上报: pkg=" + packageName + " src=" + src + " count=" + n)
        if (n >= ScriptStore.CIRCUIT_THRESHOLD && !ScriptStore.isCircuitOpen(packageName)) {
            ScriptStore.openCircuit(packageName)
            Log.w(TAG, "已达阀值 " + ScriptStore.CIRCUIT_THRESHOLD + "，已暂停对该目标的注入: " + packageName)
        }
    }

    fun clearFailCount(packageName: String) = ScriptStore.clearFailCount(packageName)

    /** 框架远程通道是否可用（决定脚本能否下发到目标）。 */
    fun isRemoteAvailable(): Boolean = ScriptStore.isRemoteAvailable()

    fun loadScript(packageName: String): String? = ScriptStore.loadScript(packageName)

    fun removeScript(packageName: String) {
        ScriptStore.removeScript(packageName)
    }

    /** 标记该包为注入目标（宿主侧），模块冷启动据此过滤。 */
    fun enableTarget(packageName: String) {
        ScriptStore.enableTarget(packageName)
    }

    fun disableTarget(packageName: String) {
        ScriptStore.disableTarget(packageName)
    }

    fun isTargetEnabled(packageName: String): Boolean = ScriptStore.isTargetEnabled(packageName)

    /**
     * 卸载脚本
     */
    fun stopScript(packageName: String) {
        try {
            activeTargets[packageName]?.unloadScript()
        } catch (e: RemoteException) {
            activeTargets.remove(packageName)
        }
    }

    /**
     * 注册 UI 层日志流监听
     * @return 注销函数，页面销毁时调用
     */
    fun addLogListener(listener: (pkg: String, log: String) -> Unit): () -> Unit {
        synchronized(logListeners) { logListeners.add(listener) }
        return { synchronized(logListeners) { logListeners.remove(listener) } }
    }

    fun removeLogListener(listener: (pkg: String, log: String) -> Unit) {
        synchronized(logListeners) { logListeners.remove(listener) }
    }

    /**
     * 返回当前所有在线目标包名
     */
    fun activeTargets(): List<String> = activeTargets.keys.toList()

    fun isTargetAlive(packageName: String): Boolean {
        // 7.8：登记表已按 pkg:proc 分键（S4），只查裸包名会让"仅子进程在线"的包误判离线；聚合全部进程键。
        var alive = false
        for (key in keysOf(packageName)) {
            val executor = activeTargets[key] ?: continue
            try {
                if (executor.ping()) alive = true
            } catch (e: RemoteException) {
                activeTargets.remove(key)
            }
        }
        return alive
    }

    /**
     * R1.2：在线进程数（框架级 + 引擎级取较大者）。
     * - 引擎级 = 自建 Binder 注册表（精确"JS 引擎活着"，但宿主进程死后为 0）；
     * - 框架级 = getRunningTargets() 中 UP_TO_DATE/RELOADING 的目标（框架可观测，宿主死后仍反映注入状态）；
     * 两者互补：宿主未运行时 Dashboard 不再误报 0。
     * 注意：两者量的是不同东西——框架数只说明"钩子活着"，引擎数才是"IPC 已连"；
     * Dashboard 必须把两者分开显示，否则"在线进程 1 但详情页未连接"会让人误以为计数错了
     * （2026-11-07 真机诊断）。
     */
    fun onlineCount(): Int = maxOf(engineOnlineCount(), frameworkOnlineCount())

    /** 引擎级在线进程数 = 自建 Binder 注册表大小（精确"IPC 已连"）。 */
    fun engineOnlineCount(): Int = activeTargets.size

    /** 框架级在线进程数 = 框架上报的 UP_TO_DATE/RELOADING 目标数（只说明"钩子活着"）。 */
    fun frameworkOnlineCount(): Int = try {
        FrameworkState.current()?.getRunningTargets()
            ?.count { t -> t.state == HookedTarget.State.UP_TO_DATE || t.state == HookedTarget.State.RELOADING }
            ?: 0
    } catch (_: Throwable) {
        0
    }

    /**
     * R1.2：向框架动态申请作用域（替代/加速"用户去 LSPosed Manager 手动勾选"）。
     * 回调投递到主线程（onScopeRequest 在 Binder 线程回调）。无需申请/未激活时先回调失败。
     */
    fun requestScope(packageName: String, onResult: (ok: Boolean, message: String) -> Unit) {
        val service = try { FrameworkState.current() } catch (_: Throwable) { null }
        val mainHandler = Handler(Looper.getMainLooper())
        if (service == null) {
            mainHandler.post { onResult(false, str(R.string.ipc_framework_not_connected)) }
            return
        }
        try {
            service.requestScope(listOf(packageName), object : io.github.libxposed.service.XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    mainHandler.post { onResult(true, str(R.string.ipc_scope_granted, approved.joinToString(", "))) }
                }

                override fun onScopeRequestFailed(message: String) {
                    mainHandler.post { onResult(false, message) }
                }
            })
        } catch (t: Throwable) {
            mainHandler.post { onResult(false, str(R.string.ipc_request_failed, t.message ?: "")) }
        }
    }

    /**
     * R1.3：热重载指定目标（对其运行的模块代码做热重载；STALE 目标=跑着旧代码）。
     * 回调投递主线程。
     *
     * PUSH 平面（F11）：extras 必须非空——模块侧 `onHotReloading(param.getExtras())` 据此分派
     * "reload"/"stop"（空 extras 在模块侧等价 reload，但那就退化成"只能热更、不能停"）。
     * 键名与模块侧 LSPFRIFAModule.KEY_ACTION/KEY_REV 逐字一致。
     *
     * @param rev 控制面代次；只在调用方确实持有当代 rev 时传入，未知用 -1（模块侧仅记录，不据此决策），
     *            不要用当前时间戳冒充代次。
     */
    fun hotReloadTarget(
        target: HookedTarget,
        onResult: (HotReloadResult) -> Unit,
        action: String = PUSH_ACTION_RELOAD,
        rev: Long = -1L,
    ) {
        val service = try { FrameworkState.current() } catch (_: Throwable) { null }
        val mainHandler = Handler(Looper.getMainLooper())
        if (service == null) {
            mainHandler.post { onResult(HotReloadResult(HotReloadResult.Status.FAILED, str(R.string.ipc_framework_not_connected))) }
            return
        }
        val extras = android.os.Bundle().apply {
            putString(PUSH_KEY_ACTION, action)
            putLong(PUSH_KEY_REV, rev)
        }
        try {
            service.hotReloadModule(target, extras, object : io.github.libxposed.service.XposedService.HotReloadCallback {
                override fun onHotReloadResult(t: HookedTarget, result: HotReloadResult) {
                    mainHandler.post { onResult(result) }
                }
            })
        } catch (t: Throwable) {
            mainHandler.post { onResult(HotReloadResult(HotReloadResult.Status.FAILED, str(R.string.ipc_request_failed, t.message ?: ""))) }
        }
    }

    /** R1.3：对当前所有 STALE 目标逐个发起热重载；全部完成后回调（done/total/汇总消息）。回调主线程。 */
    fun hotReloadStaleTargets(onResult: (done: Int, total: Int, message: String) -> Unit) {
        val stale = try {
            FrameworkState.current()?.getRunningTargets()
                ?.filter { it.state == HookedTarget.State.STALE }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val total = stale.size
        if (total == 0) {
            Handler(Looper.getMainLooper()).post { onResult(0, 0, str(R.string.ipc_hot_reload_none)) }
            return
        }
        var done = 0
        val lock = Any()
        stale.forEach { target ->
            // 具名 onResult：hotReloadTarget 的最后一个参数是 rev(Long)，尾随 lambda 会绑到 rev 上
            hotReloadTarget(target, onResult = { result ->
                synchronized(lock) { done++ }
                Log.i(TAG, "[hot] ${target.processName} -> ${result.status} ${result.message ?: ""}")
                if (done == total) {
                    Handler(Looper.getMainLooper()).post {
                        onResult(done, total, str(R.string.ipc_hot_reload_done, done, total, result.status.toString() + (result.message?.let { " $it" } ?: "")))
                    }
                }
            })
        }
    }
}