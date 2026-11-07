package com.bail.lspfrifa.xposed

import android.content.SharedPreferences

/**
 * 目标进程内的控制面监听器：把「宿主改了什么配置」变成「本进程要做什么」，
 * 且**完全不经过 ContentProvider**。
 *
 * 为什么需要它（本次重构的核心）：libxposed:service 只给了一个 宿主 → 目标进程 的数据原语
 * ——remote prefs（框架 daemon 存储、模块侧只读）。`IXposedService` 没有任何"配置变更推送"
 * 或"目标回调宿主"的方法（见 review/ref-libxposed-service.md 的能力矩阵），
 * 因此配置变更只能在目标侧**主动发现**：本类按固定间隔重读 [REMOTE_GROUP]（小数据组，
 * 一次 Binder 事务只搬几十~几百字节；脚本正文在每目标专属 group，不进这个组）。
 *
 * 与旧路径的关系（结构性修复）：旧实现要求目标进程先经 ContentProvider 注册 Binder，
 * 宿主才能推送"热更/停止"；真机上 provider 解析不到（binder_handshake_deferred /
 * Unknown authority）时这些指令**永久失效**，只剩冷启动一次机会。本类不依赖 provider，
 * 因此 provider 不可见时：启用/停用/热更/卸载 照常工作；provider 只保留给日志回传。
 *
 * 为什么是轮询而不是监听：模块侧 `getRemotePreferences` 返回的 SharedPreferences 是否真能
 * 推送 OnSharedPreferenceChangeListener 取决于框架实现（上游 API 未承诺），不能作为唯一机制。
 * shortcut: 无变更推送原语 → 轮询（活跃 1s / 空闲 5s）；若上游增加监听 API，应替换掉轮询。
 */
internal class RemoteConfigWatcher(
    private val targetPackage: String,
    /** 取 REMOTE_GROUP 的只读视图；框架不可用时返回 null 或抛异常，均按"读不到"处理。 */
    private val prefs: () -> SharedPreferences?,
    private val onEnable: () -> Unit,
    private val onDisable: () -> Unit,
    private val onReload: () -> Unit,
    private val onUnload: () -> Unit,
    /** 与模块其它事件同一出口（logcat + EarlyLogBuffer，宿主上线后补发）。 */
    private val log: (String) -> Unit,
) {

    private companion object {
        /** 活跃（已启用）：热更延迟 ≤1s，用户点"运行"后基本即时生效。 */
        const val ACTIVE_INTERVAL_MS = 1000L

        /** 空闲（未启用/未注入）：等宿主打开开关，5s 一轮，成本可忽略。 */
        const val IDLE_INTERVAL_MS = 5000L

        /** 读失败降噪：每失败这么多次才记一行（框架短暂不可用时不刷屏）。 */
        const val READ_FAIL_LOG_EVERY = 30
    }

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        running = true
        Thread(::loop, "lspfrifa-config-watch").apply { isDaemon = true }.start()
    }

    /**
     * F9：热重载/停用时停轮询。旧代次线程必须自行退出（框架要求换代码前旧代次线程全部停掉），
     * 不可恢复：需要重开时停止后由新代次新建实例。线程在下一轮 sleep 返回时退出（≤5s）。
     */
    fun stop() {
        running = false
    }

    private fun loop() {
        var prev = read()
        var fails = 0
        log(
            "event=watch_start pkg=$targetPackage enabled=${prev.enabled} " +
                "circuit=${prev.circuitOpen} rev=${prev.rev}"
        )
        while (running) {
            try {
                Thread.sleep(if (prev.enabled) ACTIVE_INTERVAL_MS else IDLE_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            val next = read()
            if (!next.readable) {
                fails++
                if (fails % READ_FAIL_LOG_EVERY == 1) {
                    log("event=watch_read_fail pkg=$targetPackage fails=$fails")
                }
            } else {
                if (fails > 0) log("event=watch_read_recover pkg=$targetPackage fails=$fails")
                fails = 0
            }
            val action = decide(prev, next)
            prev = next
            if (action == RemoteAction.NONE) continue
            log(
                "event=watch_${action.name.lowercase()} pkg=$targetPackage rev=${next.rev} " +
                    "enabled=${next.enabled} circuit=${next.circuitOpen} unload=${next.unload}"
            )
            try {
                when (action) {
                    RemoteAction.ENABLE -> onEnable()
                    RemoteAction.DISABLE -> onDisable()
                    RemoteAction.RELOAD -> onReload()
                    RemoteAction.UNLOAD -> onUnload()
                    RemoteAction.NONE -> Unit
                }
            } catch (t: Throwable) {
                // 动作失败不能杀死轮询：下一轮/下一代次仍要能恢复
                log("event=watch_action_failed pkg=$targetPackage action=${action.name} err=${t.message}")
            }
        }
    }

    /** 读一次控制面快照。任何异常都归一为 readable=false（绝不向上抛）。 */
    private fun read(): RemoteSnapshot = try {
        val p = prefs()
        if (p == null) {
            RemoteSnapshot()
        } else {
            RemoteSnapshot(
                readable = true,
                enabled = p.getStringSet(LSPFRIFAModule.KEY_ENABLED, null)
                    ?.contains(targetPackage) == true,
                circuitOpen = p.getBoolean(LSPFRIFAModule.circuitKey(targetPackage), false),
                rev = p.getInt(LSPFRIFAModule.revKey(targetPackage), 0),
                unload = p.getBoolean(LSPFRIFAModule.unloadKey(targetPackage), false),
            )
        }
    } catch (_: Throwable) {
        RemoteSnapshot()
    }
}

/** 控制面快照（一轮轮询读到的全部字段）。 */
internal data class RemoteSnapshot(
    val readable: Boolean = false,
    val enabled: Boolean = false,
    val circuitOpen: Boolean = false,
    val rev: Int = 0,
    val unload: Boolean = false,
)

/** 由快照差异得出的单一动作（一轮只做一个：其余会在后续轮次被重新判定）。 */
internal enum class RemoteAction { NONE, ENABLE, DISABLE, RELOAD, UNLOAD }

/**
 * 状态机：`prev` → `next` 该做什么。纯函数，便于单测覆盖全部分支。
 *
 * 顺序即优先级：熔断 > 启用开关 > 停止指令 > 热更指令。
 */
internal fun decide(prev: RemoteSnapshot, next: RemoteSnapshot): RemoteAction {
    // 本轮读不到 ⇒ 不知道状态，什么都不做（绝不能把"读不到"当成"被停用"去卸载脚本）
    if (!next.readable) return RemoteAction.NONE
    // 从"读不到"恢复：把上一轮当成空基准重建，避免把不可读期间误判成状态翻转
    val p = if (prev.readable) prev else RemoteSnapshot(readable = true)

    return when {
        // 熔断断闸：宿主判定该脚本连续失败 → 停止注入
        next.circuitOpen && !p.circuitOpen -> RemoteAction.DISABLE
        // 未启用
        !next.enabled -> if (p.enabled) RemoteAction.DISABLE else RemoteAction.NONE
        // 新启用（含从熔断恢复：宿主合闸会推进 rev，下一轮走 RELOAD）
        !p.enabled -> RemoteAction.ENABLE
        // 停止指令：unload 标记与 rev 同一次提交写入
        next.unload && next.rev != p.rev -> RemoteAction.UNLOAD
        // 热更指令
        next.rev != p.rev -> RemoteAction.RELOAD
        else -> RemoteAction.NONE
    }
}
