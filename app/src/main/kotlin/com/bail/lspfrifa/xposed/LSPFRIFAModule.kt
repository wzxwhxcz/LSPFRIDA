package com.bail.lspfrifa.xposed

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.bail.lspfrifa.R
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * libxposed 102 规范标准模块入口。
 * 无参构造函数；框架自动扫描 META-INF/xposed/java_init.list 注册。
 *
 * 初始化时机（照 LSPilot 同款）：onPackageLoaded 触发时目标进程 Application 尚未创建
 * （ActivityThread.currentApplication() 为 null），因此这里只 hook
 * ActivityThread.callApplicationOnCreate，待 Application 真正创建后再执行
 * "是否启用 → 加载引擎 → 握手宿主 → 拉取脚本" 全流程。
 */
class LSPFRIFAModule : XposedModule() {

    companion object {
        private const val TAG = "LSPFRIFA-Hook"
        private const val MODULE_PACKAGE = "com.bail.lspfrifa"
        private const val PROVIDER_URI = "content://$MODULE_PACKAGE.config_provider"

        // R1.1：框架远程 prefs 双端键约定（与宿主 ScriptStore.REMOTE_GROUP/KEY_ENABLED/scriptKey 严格一致；
        // 宿主经 XposedService 写，模块经 XposedInterface 只读——不依赖宿主进程存活）
        internal const val REMOTE_GROUP = "lspfrifa_config"
        internal const val KEY_ENABLED = "enabled"

        /** 旧键（升级前数据，仅回退读）。 */
        private fun scriptKey(pkg: String) = "script." + pkg

        /** D15：指针键 -> 该包专属 group 名。 */
        private fun scriptGroupPointerKey(pkg: String) = "scriptgroup." + pkg

        /**
         * D15：专属 group 名（与宿主 ScriptStore.scriptGroupOf 严格一致，改动必须双端同步）。
         *
         * 编码必须**单射**：旧实现 `replace('.','_')` 让 `com.a_b` 与 `com.a.b` 落到同一 group
         * → 两个目标的脚本互相覆盖/投错。现将 '_' 转义为 "_5f" 再转 '.'，故可逆无碰撞。
         */
        internal fun scriptGroupOf(pkg: String) =
            "lspfrifa_s_" + pkg.replace("_", "_5f").replace('.', '_')

        /** D15：专属 group 内的键。 */
        private const val INNER_KEY_CODE = "code"

        /** D12：熔断闸键（与宿主 ScriptStore.circuitKey 严格一致）。闸断 = 不尝试注入。 */
        internal fun circuitKey(pkg: String) = "circuitOpen." + pkg

        /**
         * R1：控制面代次键（与宿主 ScriptStore.revKey / unloadKey 严格一致）。
         *
         * 为何需要：libxposed:service **没有**配置推送原语（javap 实核 102：IXposedService 只有
         * scope/热重载/remote prefs/remote files，无变更回调），目标进程无法被"通知"，
         * 只能自己按 [RemoteConfigWatcher] 的节奏重读本组并比较 rev。
         */
        internal fun revKey(pkg: String) = "rev." + pkg

        /** R1：停止标记（与 rev 同一次 commit 写入，因此不会与热更错配）。 */
        internal fun unloadKey(pkg: String) = "unload." + pkg

        /**
         * D3③：类加载监听开关（与宿主 HookModeStore.KEY_LOADCLASS_WATCH 严格一致）。
         * 默认关（激进模式）——loadClass 是目标 App 的热路径，由用户显式开启。
         */
        private const val KEY_LOADCLASS_WATCH = "loadclass_watch"

        /**
         * D2：早期注入总开关。
         *
         * 关掉即退回“仅 Application 后注入”的旧行为（零风险回滚路径）。
         * 保留它的直接原因：早期挂载与目标自身启动并行，存在时序竞争
         * （“脚本一定早于 Application.onCreate”并非保证，见设计文档 D2），
         * 出问题时用户需要一个不重新发包就能退回的开关。
         */
        private const val EARLY_INJECT_ENABLED = true

        /**
         * 防重入：onPackageReady 已处理过该包（不代表成功 —— 成功与否看下面的集合）。
         */
        private val earlyAttempted = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        /**
         * 关键语义（曾因混用而引入 bug）：**只有在提前阶段“真的把脚本载进引擎”时才置位**。
         *
         * 它唯一的作用是让 Application 阶段跳过重复 loadScript（重载会 unload+recreate，
         * 清掉已挂 Interceptor 制造失效窗口）。
         *
         * 反例（若不区分“尝试过”与“成功过”）：提前阶段因引擎加载失败/读不到脚本/无 remote 配置
         * 等原因未载脚本时，Application 阶段会误以为已载而跳过 loadInitialScript ——
         * 那么 Provider 回退与三态延迟重试全被绕过，表现为“永不注入”。
         */
        private val earlyScriptLoaded = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        // t14：注入提示开关（与宿主 InjectHintStore.KEY 严格一致）——冷注入路径的 hint 源：
        // 宿主 InjectHintStore.setEnabled 双通道写 remote prefs，模块此处只读
        private const val KEY_HINT = "hint_inject"

        // Provider 不可达（宿主未运行/被停用/不可见等）时的启用检查重试：
        // 失败不再视为"未选中"直接放弃，而是延迟重试，等宿主恢复后继续初始化链。
        private const val DEFERRED_CHECK_ATTEMPTS = 10
        private const val DEFERRED_CHECK_DELAY_MS = 3000L

        /**
         * S3：快速重试（10×3s）耗尽后的**低频永久**重试间隔（60s，无上限）。
         *
         * 旧实现在 30s 后 giveup，日志还写着"宿主恢复后自动重试"—— 那是假的：初始握手失败时
         * 根本没有 linkToDeath（无 receiver 即无死亡监听），"宿主恢复"这个事件没有任何
         * 事件源会叫醒我们。于是宿主被 MIUI 清后台 / 用户两分钟后才打开 → 该目标进程此后
         * **永久**无日志、无热更通道，只能杀进程。一次 prefs 读 / 一次 provider call 每分钟的
         * 成本可忽略。停止条件 = 进程退出（守护线程）或热重载拆卸（[generationAlive]）。
         */
        private const val SLOW_RETRY_MS = 60_000L

        /** F9：热重载推送载荷键（宿主 IpcManager 用同一组字面量塞进 hotReloadModule 的 Bundle）。 */
        internal const val KEY_ACTION = "lspfrifa.action"
        internal const val KEY_REV = "lspfrifa.rev"
        internal const val ACTION_RELOAD = "reload"
        internal const val ACTION_STOP = "stop"

        /** S4：register_ipc extras 键，值 = 完整进程名（主进程=包名，子进程=pkg:proc）。宿主 IpcManager.registerTarget 读取。 */
        internal const val KEY_PROCESS_NAME = "process_name"

        /**
         * S4：本进程名（多进程目标里同一个包会有多个进程各自注册，宿主据此分键；AIDL 不变）。
         *
         * fail-open 纪律：任何一步失败返回 null，宿主退回按包名注册（与改动前行为一致），
         * 绝不让"拿不到进程名"变成"注册不了"。API 28+ 走 [android.app.Application.getProcessName]；
         * 26/27 走 ActivityThread 反射；ApplicationInfo.processName 只对主进程正确，故放最后。
         */
        internal fun processNameOf(context: android.content.Context): String? = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                android.app.Application.getProcessName()
            } else {
                Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentProcessName")
                    .invoke(null) as? String
            }
        }.getOrNull() ?: runCatching { context.applicationInfo.processName }.getOrNull()

        // 系统关键进程：即便用户误选也不注入，避免系统不稳定
        private val SYSTEM_CRITICAL = setOf(
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "android",
            MODULE_PACKAGE,
        )
    }

    /**
     * D2：提前阶段建好的路由（供 Application 阶段接管，避免双实例导致 hook 手柄丢失）。
     * onPackageReady 里已用 hook() 挂上手柄（存在 router 内部）；Application 阶段若再造一个，
     * 旧手柄就无人释放、也无法按 tag 卸载 —— 泄漏且关不掉。
     */
    @Volatile
    private var earlyRouter: HookRouter? = null

    /**
     * F2：提前线程完成闩锁。Application 阶段若发现提前线程还在跑（引擎正在加载），
     * 短暂等待它把脚本载完，而不是抢在它前面另建一个 Router。
     */
    private val earlyLatches =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    /**
     * S3/F8：每包的运行期句柄（路由 + 是否只建了路由还没跑完初始化链）。
     * 替代原来单独的 configWatchers 映射：轮询器的生命周期与"路由是否存在"是同一件事
     * （F8 要求轮询先于路由存在，enable 动作再按需把路由建出来），一张表就不会出现
     * "有轮询没路由 / 有路由没轮询"的半状态。
     */
    private class RuntimeSlot(
        /** 提前阶段（onPackageReady）就能给出的路由；轮询先于初始化链时不为 null。 */
        @Volatile var router: HookRouter? = null,
        /** true = 本包还没跑过 [runInitChain]（引擎/IPC 通道都缺）；enable 动作必须补跑它，只 reload 脚本会残缺。 */
        @Volatile var needsInit: Boolean = true,
        /** Application 阶段回填：DISABLED 的目标被用户改启用时，补跑初始化链需要它。 */
        @Volatile var app: android.app.Application? = null,
        @Volatile var watcher: RemoteConfigWatcher? = null,
        /**
         * F9：代次失效标志。热重载拆卸时置位，所有基于它的旧重试循环自行退出 ——
         * 否则旧代次的线程会在新代次重建后继续跑（文档明确要求旧代次停掉全部模块线程）。
         */
        val alive: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(true),
    )

    private val runtimes = java.util.concurrent.ConcurrentHashMap<String, RuntimeSlot>()

    /**
     * S6：已过 Application 阶段的补跑防重入（按包）。
     *
     * 为何需要独立集合而不是复用 earlyAttempted：热重载路径下 earlyAttempted 里已经有该包，
     * 但"提前线程跑过"与"Application 阶段的初始化链跑过"是两件事 —— 前者不建 TargetIpcServer、
     * 不握手、不装 TargetIpcServer 的消息回调，不能替代后者。
     */
    private val applicationPhaseStarted = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * D14：统一事件日志（本地 logcat + 早期 ring buffer）。
     * 握手前 logReceiver 尚未建立，此期间的 record 会在宿主上线后补发
     * （对接点：TargetIpcServer 握手成功时调用 EarlyLogBuffer.flush）。
     */
    private fun record(priority: Int, message: String) {
        log(priority, TAG, message)
        EarlyLogBuffer.add(message)
    }

    /** 启用检查三态：Provider 明确回答 开/关；无法判定时为 UNKNOWN（延迟重试）。 */
    private enum class TargetCheck { ENABLED, DISABLED, UNKNOWN }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        record(Log.INFO, "event=module_loaded process=${param.processName}")

        // 第二阶段（docs/Zygote-Injection-Design.md §3.5）：在本进程最早的模块回调里只探一次
        // gate 标记并写快照；JSON 由 GumJsBridge.loadScript 惰性读取（不在本回调触碰 native 库，
        // 避免把 39 MB 引擎库映射进并非目标应用的进程）。
        // 纪律：**只观测、不决策**。gate 缺失/非 gate 子进程 = 记 absent，第一阶段链路零改动。
        val gate = ZygoteGate.probe()
        if (gate.hit) {
            record(
                Log.INFO,
                "event=zygote_gate_hit pkg=" + param.processName +
                    " gate=" + (gate.name ?: "") +
                    " ppid=" + (gate.ppid?.toString() ?: ""),
            )
        } else {
            record(Log.INFO, "event=zygote_gate_absent pkg=" + param.processName)
        }
        // 纯内存快照；try/catch 只为不让观测代码打断模块装载（防御性，理论上不抛）。
        try {
            ZygoteGate.record(gate)
        } catch (t: Throwable) {
            record(Log.WARN, "event=zygote_gate_record_failed pkg=" + param.processName + " err=" + t.message)
        }
    }

    /**
     * D1/A：提前注入入口（libxposed 102 的第二阶段回调，官方定位：“app classloader 已就绪、
     * 准备创建 Application”）。
     *
     * 为何能提前：注入链四段里，①引擎准备（只需进程存在）②hook 就绪（需 app classloader）
     * ④启用判定（只需 remote prefs）都不依赖 Context —— 只有③宿主协同（register_ipc/日志上 UI）
     * 需要。官方示例 ModuleMainKt.kt 已证实本回调内可直接用 getRemotePreferences / hook(...)。
     *
     * 关键约束（否则全部 hook 静默 MISS）：必须用 param.classLoader —— 它是 AppComponentFactory
     * 实际使用的那个 CL，可能与 getDefaultClassLoader() 不同。
     *
     * 性能纪律（F2 的教训）：重活全部丢守护线程，绝不阻塞框架回调所在的目标主线程。
     */
    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!EARLY_INJECT_ENABLED) return
        val targetPackage = param.packageName
        if (targetPackage in SYSTEM_CRITICAL) return

        val appClassLoader = param.classLoader

        // 【F2 修复】路由的构造与**发布**必须在本同步段完成，不能等后台线程。
        //
        // 旧顺序：后台线程先 getRemotePreferences → loadLibrary(39 MB) → GumJsBridge.init()
        // → 才 earlyRouter = router。而框架在 onPackageReady 返回后立刻继续创建 Application，
        // 于是 Application 阶段常见**更早**到达，看到 earlyRouter == null 就另建 Router_B，
        // 并把三个进程级槽位（syncHandler / messageCallback）指向 B；后台线程随后又把它们
        // 指回 Router_A —— 结果是"提前阶段挂的 hook 手柄无人释放 + 日志整条断掉"。
        //
        // HookRouter 构造只赋值字段（零 IO、零 native），因此可以安全地放进同步段。
        val router = HookRouter(
            targetPackage = targetPackage,
            targetLoader = appClassLoader,
            appContext = null,
            hooker = { m -> hook(m) },
            hostLog = { msg -> record(Log.INFO, msg) },
        )
        earlyRouter = router
        val latch = java.util.concurrent.CountDownLatch(1)
        earlyLatches[targetPackage] = latch

        Thread {
            try {
                runEarlyInject(targetPackage, appClassLoader, router)
            } finally {
                latch.countDown()
            }
        }.apply {
            isDaemon = true
            name = "lspfrifa-early"
        }.start()
    }

    /**
     * 提前注入：只做不需 Context 的部分（引擎 + 路由 + 脚本）。
     *
     * 不在这里做的：register_ipc 握手、日志上行、Toast —— 它们都要 Context，
     * 留在 Application 阶段的 [runInitChain] 完成（后者仅在 earlyScriptLoaded 置位时才跳过重载）。
     */
    private fun runEarlyInject(targetPackage: String, appClassLoader: ClassLoader, router: HookRouter) {
        try {
            if (!earlyAttempted.add(targetPackage)) {
                record(Log.INFO, "event=early_skip_already pkg=" + targetPackage)
                return
            }

            // 熔断闸（与 Application 阶段同源）
            try {
                val open = getRemotePreferences(REMOTE_GROUP).getBoolean(circuitKey(targetPackage), false)
                if (open) {
                    record(Log.WARN, "event=early_circuit_open_skip pkg=" + targetPackage)
                    return
                }
            } catch (_: Throwable) {
            }

            // 启用判定：只能用 remote prefs（此刻无 Context，查不了 Provider）
            val enabled = try {
                val set = getRemotePreferences(REMOTE_GROUP).getStringSet(KEY_ENABLED, null)
                set?.contains(targetPackage)
            } catch (_: Throwable) {
                null
            }
            if (enabled != true) {
                // null = 读不到（框架未下发）→ 不在此阶段判定，留给 Application 阶段走三态逻辑
                record(Log.INFO, "event=early_check_skip pkg=" + targetPackage + " enabled=" + enabled)
                return
            }

            // ① 引擎（无任何依赖）——router 已由 onPackageReady 同步段构造并发布
            System.loadLibrary("gumjs_bridge")
            GumJsBridge.init()

            // ②.5 同步安装通道（契约 §2）：Java.use().m.implementation 的**同步反馈**落点。
            //
            // 为何必须在 loadScriptEarly 之前注册：新脚本注册 hook 的时刻就在 loadScript 里，
            // 晚一步注册 = 第一批 implementation 赋值走不到同步通道（cpp lspSync 拿不到 handler
            // 只能回 {"ok":false}，脚本侧同步 throw，用户看到"hook 挂不上"）。
            // 失败只记 WARN 不中断：其余能力（legacy send 观察模式 / toast）仍然可用。
            runCatching { GumJsBridge.setSyncHandler { json -> router.handleBridgeSync(json) } }
                .onFailure { record(Log.WARN, "event=sync_handler_register_failed err=" + it.message) }

            // ★ 关键：必须先把消息回调挂上，再去加载脚本。
            //
            // 为何（这是一个真实缺陷的修复，不是防御性代码）：
            //   GumJsBridge._messageCallback 默认为 null，全项目唯一赋值点是 TargetIpcServer.init。
            //   而本函数（提前阶段）**不创建 TargetIpcServer**（它需要 Context，留到 App 阶段）。
            //   若此处不注册，早期加载的脚本执行 LSP.hook() → send() → cpp on_message
            //   → GumJsBridge.dispatchMessage → _messageCallback==null → **消息被静默丢弃**；
            //   随后 App 阶段又因 earlyScriptLoaded 已置位而跳过 loadInitialScript
            //   → hook 永远不会被注册，表现为“脚本加载成功但什么也没发生”。
            //
            // 回调内容与 TargetIpcServer.init 保持一致（先给 HookRouter，再上行宿主）；
            // 宿主通道此刻不存在，故未消费的消息写入 EarlyLogBuffer，握手后由
            // registerLogReceiver 一次性补发（这正是 D14 缓冲存在的意义）。
            GumJsBridge.registerMessageCallback(object : GumJsBridge.OnScriptMessage {
                override fun onScriptMessage(message: String) {
                    // 本回调运行在 cpp 的 gum-js-loop 线程：任意未捕获异常会杀掉**整个目标进程**，
                    // 故最外层必须全局兜底（record/EarlyLogBuffer 本身也可能在极端情况下抛）。
                    runCatching {
                        Log.i("LSPFRIFA-Frida", "[" + targetPackage + "] " + message)
                        try {
                            if (router.tryHandle(message)) return@runCatching
                        } catch (t: Throwable) {
                            record(Log.WARN, "event=early_dispatch_err err=" + t.message)
                        }
                        // 未消费（脚本 console.log / 自定义 send / 暂无 context 的 toast）：
                        // 此时无 logReceiver，不补缓冲就会永久丢失（flush 后 add 为空操作，无重复风险）。
                        EarlyLogBuffer.add(message)
                    }
                }
            })
            record(Log.INFO, "event=early_router_ready pkg=" + targetPackage)

            // D3①：路由就绪后立即 flush 一次（脚本重跑场景下，待挂项可能已可解析）
            runCatching { router.flushAtAnchor() }

            // ④ 脚本：只读 remote prefs（Provider 需要 Context，留给后续）。
            //    只有确实载入成功才置位 earlyScriptLoaded —— 否则 App 阶段必须继续尝试
            //    （它还有 Provider 回退与三态重试，这些是早期阶段拿不到的）。
            if (loadScriptEarly(targetPackage)) {
                earlyScriptLoaded.add(targetPackage)
            }
        } catch (t: Throwable) {
            record(Log.WARN, "event=early_inject_failed pkg=" + targetPackage + " err=" + t.message)
        }
    }

    /**
     * 提前阶段的脚本读取（仅 remote prefs 两通道，不碰 Provider）。
     * @return true = 脚本确实已载入引擎（此时 App 阶段才允许跳过重载）
     */
    private fun loadScriptEarly(packageName: String): Boolean {
        try {
            val prefs = getRemotePreferences(REMOTE_GROUP)
            val pointer = prefs.getString(scriptGroupPointerKey(packageName), null)
            val code = if (!pointer.isNullOrBlank()) {
                getRemotePreferences(pointer).getString(INNER_KEY_CODE, null)
            } else {
                prefs.getString(scriptKey(packageName), null)
            }
            if (code.isNullOrBlank()) {
                record(Log.INFO, "event=early_no_script pkg=" + packageName + " (App 阶段可走 Provider 回退)")
                return false
            }
            if (GumJsBridge.loadScript(code)) {
                record(
                    Log.INFO,
                    "event=early_script_loaded pkg=" + packageName + " size=" + code.length,
                )
                return true
            }
            record(Log.WARN, "event=early_script_load_failed pkg=" + packageName)
            return false
        } catch (t: Throwable) {
            record(Log.WARN, "event=early_script_read_failed pkg=" + packageName + " err=" + t.message)
            return false
        }
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        val targetPackage = param.packageName

        // 过滤：排除自身模块进程与系统关键进程
        if (targetPackage in SYSTEM_CRITICAL) return

        // 时机坑修复：此刻 Application 尚未创建，不能直接初始化；
        // 照 LSPilot 同款 hook Instrumentation.callApplicationOnCreate（公共 API，各 ROM 稳定；
        // 注意不是 ActivityThread 的内部同名方法——小米 ROM 可能魔改/移除），
        // 等目标进程 Application 就绪后再执行完整初始化链。
        try {
            val instrumentation = Class.forName("android.app.Instrumentation")
            val applicationClass = Class.forName("android.app.Application")
            val callAppCreate = instrumentation.getDeclaredMethod("callApplicationOnCreate", applicationClass)
            hook(callAppCreate).intercept { chain ->
                val app = chain.getArg(0) as? android.app.Application
                record(Log.INFO, "event=application_created pkg=$targetPackage")
                if (app != null) {
                    // F2：初始化链后台化——跨进程 Provider 调用 + Native 引擎加载 + Binder 握手会阻塞主线程，
                    // 直接拖慢目标 App 的 Application.onCreate；移到守护后台线程并行执行。
                    // 流程/策略不变（三态判定、延迟重试、握手/拉取脚本顺序均保持原样）。
                    Thread {
                        onApplicationCreated(targetPackage, app)
                    }.apply {
                        isDaemon = true
                        name = "lspfrifa-init"
                    }.start()
                }

                // D3①：锚点 flush —— 在 Application.onCreate 执行**之前**（proceed 前），
                // 尝试把待挂队列里“此刻已可解析”的 hook 挂上。
                //
                // 为何值得跑在主线程：Application 之前的资源极其稀缺，这是少数几个
                // “框架保证会执行且我们已拦到”的时机；且 flushPending 有上限（FLUSH_MAX_ITEMS）
                // 且队列空时立即返回（成本≈0），因此可估界。
                runCatching { earlyRouter?.flushAtAnchor() }

                chain.proceed()
            }
            record(Log.INFO, "event=app_hook_armed pkg=$targetPackage")
        } catch (t: Throwable) {
            // F7/S7：这是整条注入链的唯一入口，装不上就没有任何后续 —— 必须让用户看见（record 进 ring buffer）
            record(Log.ERROR, "event=arm_failed pkg=$targetPackage err=${t.message}")
        }

        // 【F8 修复 · 核心】控制面轮询**无条件、尽早**启动，与"是否启用"的判定完全解耦。
        //
        // 旧实现在 runInitChain 里才 startConfigWatcher，而 runInitChain 只对 ENABLED/UNKNOWN
        // 可达 ⇒ 进程启动时是 DISABLED 的目标永远不会有轮询器 ⇒ 用户之后在宿主 UI 勾选它
        // （宿主写 KEY_ENABLED + rev 进 remote prefs）时，**已在运行的目标进程无动于衷**，
        // 必须重启才生效。改成"开关决策与加载决策分开"后：
        //   轮询器（空闲 5s 转）发现 enabled 翻转 → onEnable → 按需跑初始化链（needsInit）。
        //
        // 纪律（不能回退的约束）：这里只把 onPackageReady 已构造好的 **HookRouter**（构造仅赋值字段，
        // 零 IO/零 native）放进 RuntimeSlot；真正的重活（39 MB 引擎 + 脚本）全部留在初始化链里 ——
        // 用户从未启用的目标依旧不会加载引擎，与改动前一致。
        //
        // shortcut: 轮询是兜底路径（框架可热重载但可能回 HOT_RELOAD_UNSUPPORTED），故无条件的它必须留在这里，
        //   热重载推送只作加速；若上游给出配置变更推送原语，才可以把轮询降级/去掉。
        startConfigWatcher(targetPackage, earlyRouter)
    }

    // ==================== F9：PUSH 面（框架发起热重载，宿主 hotReloadModule(extras) 送达） ====================

    /**
     * F9：框架要换掉本代次代码 → 这里做**真拆卸**，不是记个标志位。
     *
     * 为何必须真拆（上游 javadoc 契约）：返回 true 即声明"旧代次可退役"，框架随后换代码；
     * 换完后本实例的线程/hook 仍跑在旧代码上，每次热更泄漏一批，且旧代次线程会与新代次
     * 抢同一份进程级资源（syncHandler / messageCallback）。
     *
     * 载荷 [KEY_ACTION]/[KEY_REV] 由宿主 hotReloadModule(extras) 塞入（宿主侧常量
     * IpcManager.PUSH_KEY_ACTION/PUSH_KEY_REV，字面量必须逐字一致）。
     * **空载荷 = 裸热重载** → 按 reload 处理，绝不解释成 stop（那会把一次热更变成永久停用）。
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean = try {
        val extras = param.extras
        val action = extras?.getString(KEY_ACTION) ?: ACTION_RELOAD
        record(
            Log.INFO,
            "event=hot_reloading action=" + action +
                " rev=" + (extras?.getLong(KEY_REV, -1L) ?: -1L) +
                " pkgs=" + runtimes.keys,
        )
        teardownGeneration(param)
        true
    } catch (t: Throwable) {
        // 拆卸失败宁可让框架报 FAILED：返回 true 会让旧 hook 在新代码下继续命中（未定义行为）
        record(Log.ERROR, "event=hot_reloading_failed err=" + t.message)
        false
    }

    /**
     * F9：拆掉本代次持有的全部进程级资源。
     *
     * 顺序不可颠倒：先置 [RuntimeSlot.alive]（让重试循环自己退出）→ 停轮询 → 卸 hook → 最后
     * 卸脚本引擎。反过来会在卸引擎的瞬间仍有 hook 命中，cpp 回调已释放的 JS 对象。
     */
    private fun teardownGeneration(param: XposedModuleInterface.HotReloadingParam) {
        runtimes.values.forEach { slot ->
            slot.alive.set(false)
            slot.watcher?.stop()
            slot.watcher = null
            slot.router?.let { r -> runCatching { r.unhookAll() } }
        }
        runCatching { GumJsBridge.unloadScript() }
        // 旧代次的闭包捕获旧实例：不清掉会被新代次的 native 回调继续调用
        runCatching { GumJsBridge.registerMessageCallback(null) }
        runCatching { GumJsBridge.setSyncHandler(null) }
        // 交棒（契约）：新代次唯一的 Application 来源。无 Application（还没过 App 阶段）就交 null
        param.setSavedInstanceState(runtimes.values.mapNotNull { it.app }.firstOrNull())
        record(Log.INFO, "event=generation_torn_down pkgs=" + runtimes.keys)
    }

    /**
     * F9/S6：新代次重建 —— **已过 Application 阶段**的唯一补跑入口。
     *
     * 为何只能在这里补跑：上游明文"热重载后不会重放 package 生命周期回调"，即
     * onPackageLoaded/onPackageReady 不会再被调用；而本进程的 Application.onCreate 早已执行过，
     * callApplicationOnCreate 钩子也不会再命中。若不在本回调里直接用交棒过来的 Application
     * 重建，热重载后整个模块静默死掉（这正是 applicationPhaseStarted 那条死路径要补的洞）。
     */
    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        val action = param.extras?.getString(KEY_ACTION) ?: ACTION_RELOAD
        // 旧代次手柄随换代码已作废，这里只是兜底释放，异常不阻断重建
        runCatching { param.oldHookHandles.forEach { it.unhook() } }
        if (action == ACTION_STOP) {
            record(Log.INFO, "event=hot_reloaded_stopped pkg=" + param.processName)
            return
        }
        val app = param.savedInstanceState as? android.app.Application
        if (app == null) {
            // shortcut: 只覆盖"App 阶段之后的热重载"，App 之前的热重载要等目标进程重启；如需即时生效应在 onModuleLoaded 重装 callApplicationOnCreate 钩子。
            record(Log.WARN, "event=hot_reloaded_no_app pkg=" + param.processName + " (等下次目标启动)")
            return
        }
        // 进程名 -> 包名（主进程二者相同，子进程 com.x:push 取冒号前）
        val targetPackage = processNameOf(app)?.substringBefore(':')
            ?: param.processName.substringBefore(':')
        record(Log.INFO, "event=hot_reloaded pkg=$targetPackage rev=" + (param.extras?.getLong(KEY_REV, -1L) ?: -1L))
        runInitChain(targetPackage, app)
    }

    /** S3/F9：本包代次是否仍存活（热重载拆卸后旧重试循环据此退出）。 */
    private fun isAlive(targetPackage: String): Boolean =
        runtimes[targetPackage]?.alive?.get() ?: true

    /**
     * 加载 native 引擎（幂等）。
     *
     * 热重载后新代次再调 loadLibrary 会抛 "already loaded in another classloader" ——
     * 库确实已在进程里，继续用即可，绝不能因为这一句中止整条初始化链。
     */
    private fun ensureEngineLoaded() {
        runCatching { System.loadLibrary("gumjs_bridge") }
            .onFailure { record(Log.WARN, "event=engine_load_skipped err=" + it.message) }
        GumJsBridge.init()
    }

    /** Application 就绪后执行完整初始化链。 */
    private fun onApplicationCreated(targetPackage: String, app: android.app.Application) {
        // S6：每代次每包只进一次。三条路（callApplicationOnCreate 钩子 / 延迟检查 / 轮询启用）
        // 都会到这里，而 runInitChain 只在链末尾才把 needsInit 置 false —— 并发重入会造出
        // 两个 TargetIpcServer 和两次 39 MB 引擎初始化。
        if (!applicationPhaseStarted.add(targetPackage)) {
            record(Log.INFO, "event=app_phase_skip_dup pkg=$targetPackage")
            return
        }
        // F8：无论启用与否都回填 Application —— DISABLED 的目标被用户在宿主 UI 改启用时，
        // 轮询器要靠它补跑初始化链（此刻早于下一次轮询，无竞态）。
        runtimes.getOrPut(targetPackage) { RuntimeSlot() }.app = app
        when (checkTargetEnabled(app, targetPackage)) {
            TargetCheck.DISABLED -> {
                record(Log.INFO, "event=skip_not_selected pkg=$targetPackage")
            }
            TargetCheck.ENABLED -> {
                runInitChain(targetPackage, app)
            }
            TargetCheck.UNKNOWN -> {
                // 【F1 修复 · 核心】"无法确定"不等于"不要注入"。
                //
                // 旧实现在这里只做 scheduleDeferredInit(10×3s) 然后 giveup —— 真机上
                // provider 解析不到（双开/分身跨 userId、HMA 类隐藏模块、宿主被 force-stop、
                // 目标 manifest 无 <queries>）时就是这条分支，结果是引擎不加载、hook 不安装。
                // 但注入本身**不需要** Context/Provider（remote prefs 由框架 daemon 提供）。
                //
                // 新语义：先照常注入（降级：无 Binder 日志/热更通道，改由 RemoteConfigWatcher
                // 轮询控制面发现热更/停止），同时后台继续尝试握手——宿主一旦可达就补上通道。
                record(Log.WARN, "event=target_check_unknown_degrade pkg=$targetPackage (注入继续，仅降级 IPC)")
                runInitChain(targetPackage, app)
                scheduleDeferredInit(targetPackage, app)
            }
        }
    }

    /**
     * F2：取提前阶段的路由，必要时**等它把脚本载完**。
     *
     * 为什么要等：`onPackageReady` 返回后框架立刻创建 Application，而提前线程还在
     * `loadLibrary`（39 MB）+ `GumJsBridge.init()`。如果这里不等，会走进
     * `earlyRouter == null` 分支另建 Router_B —— 然后提前线程又把 syncHandler /
     * messageCallback 指回 Router_A，造成"hook 手柄无人释放 + 日志整条断"。
     *
     * 超时（800ms）后**仍然复用已发布的 router**（它在同步段就发布了，所以正常不会 null），
     * 只是不再等脚本：脚本晚到会由提前线程自己载入，[earlyScriptLoaded] 决定是否跳过热更。
     */
    private fun awaitEarlyRouter(targetPackage: String): HookRouter? {
        val latch = earlyLatches[targetPackage] ?: return earlyRouter
        try {
            if (!latch.await(800, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                record(Log.WARN, "event=early_latch_timeout pkg=" + targetPackage)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return earlyRouter
    }

    /** 初始化链：加载引擎 → 构造 IPC 实体 → 握手宿主 → 拉取持久化脚本。 */
    private fun runInitChain(targetPackage: String, app: android.app.Application) {
        // i18n：目标进程里的 Context 属于目标包，Toast 文案须用模块自身 Resources 解析。
        ModuleResources.init(app, getModuleApplicationInfo())
        // D12 熔断闸门：坏脚本已被宿主断闸 → 本次启动直接跳过注入（避免每次启动都受影响）。
        // 闸写在 remote prefs（目标进程可读、宿主可写），用户可在宿主 UI 一键合闸重试。
        try {
            val open = getRemotePreferences(REMOTE_GROUP).getBoolean(circuitKey(targetPackage), false)
            if (open) {
                record(Log.WARN, "event=circuit_open_skip pkg=" + targetPackage)
                return
            }
        } catch (_: Throwable) {
            // 读不到闸（框架未下发 remote 配置）→ 按未断闸处理，不因读失败而阻断注入
        }

        try {
            // 1. 加载 Native 引擎（F9：热重载后新代次会再次 loadLibrary 并抛 already loaded，必须走容错版）
            ensureEngineLoaded()

            // 2. 官方通道路由（P0）：JS 脚本 LSP.hook(...) → 本路由 → libxposed hook()（LSPlant）。
            //    目标类必须已被进程加载（framework 类总是可用；应用类需等其加载后再发请求）。
            //    D2：若提前阶段已建路由，则**接管**它而非新建 —— 提前挂的 hook 手柄在旧实例里，
            //    重建会丢失引用（泄漏）且无法卸载。
            // 前向引用破环：路由的 hostLog 需要 ipcServer.hostLog，而 ipcServer 又需要路由
            // ——用 ipcRef；其赋值前的日志回落 record（logcat + ring buffer），不丢。
            var ipcRef: TargetIpcServer? = null
            val upstream: (String) -> Unit = { msg ->
                val s = ipcRef
                if (s != null) s.hostLog(msg) else record(Log.INFO, msg)
            }
            val existed = awaitEarlyRouter(targetPackage)
            val hookRouter = if (existed != null) {
                existed.attachRuntime(app, upstream)
                record(Log.INFO, "event=early_router_taken_over pkg=" + targetPackage)
                existed
            } else {
                HookRouter(
                    targetPackage = targetPackage,
                    targetLoader = app.classLoader,
                    appContext = app,
                    hooker = { m -> hook(m) },
                    hostLog = upstream,
                )
            }

            // 2.4 同步安装通道（契约 §2）：每次进入本链都重挂一次 handler。
            //
            // 接管场景（earlyRouter 复用）会不会"重复注册歧义"？不会：early 路径注册的闭包捕获的
            // 是**同一个 router 实例**，这里捕获的 hookRouter 也是它，两次注册语义完全相同，
            // 后者覆盖前者不改变任何行为。反而必须重挂 —— 若 early 路径注册失败（runCatching 吞了），
            // 这里是唯一的补救点。
            // 位置必须在 loadInitialScript 之前：脚本注册 hook 的时刻就在 loadScript 里。
            runCatching { GumJsBridge.setSyncHandler { json -> hookRouter.handleBridgeSync(json) } }
                .onFailure { record(Log.WARN, "event=sync_handler_register_failed err=" + it.message) }

            // 2.5 构造 IPC 实体，路由经构造器注入 —— 回调注册那一刻 router 即非 null，
            //     不存在“构造完→setHookRouter”的丢消息窗口（该窗口在提前注入下是真实漏洞：
            //     旧版脚本在 setHookRouter 之后才加载所以无害，现在脚本早已在跑）。
            //     传入 app 上下文：宿主进程死亡后 TargetIpcServer 需要它重新注册。
            val ipcServer = TargetIpcServer(targetPackage, app, hookRouter)
            ipcRef = ipcServer

            // D3③：按开关决定是否安装类加载监听（激进模式，默认关）。
            // 失败不影响主链：监听只是“更快挂上”的优化，缺失时退化为 D3② 轮询。
            val watchOn = runCatching {
                getRemotePreferences(REMOTE_GROUP).getBoolean(KEY_LOADCLASS_WATCH, false)
            }.getOrDefault(false)
            if (watchOn) {
                runCatching { hookRouter.installClassLoaderWatcher() }
                record(Log.INFO, "event=loadclass_watch_requested pkg=" + targetPackage)
            }

            // 3. 将 Binder 通过 Provider 传递给宿主进程完成握手
            registerBinderToHost(app, targetPackage, ipcServer)

            // 4. 尝试拉取持久化初始脚本并加载
            //    D2：提前阶段已载过同一脚本时不再重载 —— 重载会 unload+recreate 整个 GumScript，
            //    把早期挂的 Interceptor 全部清掉，反而制造“hook 突然失效”的窗口。
            if (earlyScriptLoaded.contains(targetPackage)) {
                record(Log.INFO, "event=skip_reload_early_loaded pkg=" + targetPackage)
            } else {
                loadInitialScript(app, targetPackage)
            }

            // 5. R1：控制面轮询 —— 让"热更/停止/停用"在任何情况下都能生效。
            //
            // 为何必须有它（本次重构的核心）：libxposed:service 没有配置推送原语
            // （javap 实核 102：IXposedService 只有 scope/热更/remote prefs/remote files，
            // 没有任何变更回调），旧实现完全依赖"宿主经 Binder 调 loadScript/unloadScript"。
            // 真机上 provider 不可达时那条 Binder 通道根本不存在 ⇒ 热更/停止永久失效。
            // 本轮询只读 remote prefs（框架 daemon 提供，与宿主进程存活无关），因此
            // provider 死掉也照常工作。
            // F8：先把本次真正在用的 router 回填进 RuntimeSlot（轮询回调要用它），再确保轮询在跑。
            runtimes.getOrPut(targetPackage) { RuntimeSlot() }.apply {
                router = hookRouter
                needsInit = false
            }
            startConfigWatcher(targetPackage, hookRouter)

        } catch (t: Throwable) {
            // F1 配套：失败必须可见。log() 只进 logcat，用户上报时看不到，改 record()。
            record(Log.ERROR, "event=init_failed pkg=" + targetPackage + " err=" + t.message)
        }
    }

    /**
     * R1：启动控制面轮询（幂等）。
     *
     * 把 remote prefs 里的 rev/unload/enabled/circuit 变化翻译成进程内动作：
     * ENABLE → 加载脚本；DISABLE/UNLOAD → 卸 hook + 卸引擎；RELOAD → 重读脚本并重载。
     * 一切都走 remote prefs，**零 Provider 依赖**。
     */
    private fun startConfigWatcher(targetPackage: String, router: HookRouter?) {
        val slot = runtimes.getOrPut(targetPackage) { RuntimeSlot() }
        if (router != null) slot.router = router
        if (slot.watcher != null) return
        val watcher = RemoteConfigWatcher(
            targetPackage = targetPackage,
            prefs = { runCatching { getRemotePreferences(REMOTE_GROUP) }.getOrNull() },
            onEnable = {
                // F8：DISABLED 启动的目标此前没跑初始化链（无引擎、无 IPC 通道），
                // 必须补跑整条链；只 reload 脚本会留下"脚本在跑但 hook 不上报"的残缺态。
                val app = slot.app
                if (slot.needsInit) {
                    if (app != null) {
                        runInitChain(targetPackage, app)
                    } else {
                        record(Log.WARN, "event=enable_deferred pkg=$targetPackage (Application 尚未就绪)")
                    }
                } else {
                    slot.router?.let { reloadScriptFromRemote(targetPackage, it) }
                }
            },
            onDisable = { slot.router?.let { stopAll(targetPackage, it) } },
            onReload = { slot.router?.let { reloadScriptFromRemote(targetPackage, it) } },
            onUnload = { slot.router?.let { stopAll(targetPackage, it) } },
            log = { msg -> record(Log.INFO, msg) },
        )
        slot.watcher = watcher
        watcher.start()
        record(Log.INFO, "event=config_watcher_started pkg=" + targetPackage)
    }

    /** 卸载脚本 + hook（停止指令的唯一实现；Binder 与轮询两条路都走这里）。 */
    private fun stopAll(targetPackage: String, hookRouter: HookRouter) {
        runCatching {
            hookRouter.unhookAll()
            GumJsBridge.unloadScript()
            EarlyLogBuffer.add("event=script_stopped_by_remote pkg=" + targetPackage)
        }
    }

    /** 从 remote prefs 重读脚本并重载（热更路径；不依赖 Provider，也不依赖宿主存活）。 */
    private fun reloadScriptFromRemote(targetPackage: String, hookRouter: HookRouter) {
        val code = readScriptFromRemote(targetPackage)
        if (code.isNullOrBlank()) {
            record(Log.WARN, "event=reload_no_remote_script pkg=" + targetPackage)
            return
        }
        runCatching {
            hookRouter.unhookAll()
            if (GumJsBridge.loadScript(code, targetPackage)) {
                record(Log.INFO, "event=reloaded_from_remote pkg=" + targetPackage + " size=" + code.length)
                EarlyLogBuffer.add("event=script_reloaded size=" + code.length)
            } else {
                record(Log.WARN, "event=reload_failed pkg=" + targetPackage)
            }
        }
    }

    /** 读脚本正文：专属 group 指针优先，旧键兜底。只碰 remote prefs。 */
    private fun readScriptFromRemote(packageName: String): String? = try {
        val prefs = getRemotePreferences(REMOTE_GROUP)
        val pointer = prefs.getString(scriptGroupPointerKey(packageName), null)
        if (!pointer.isNullOrBlank()) {
            getRemotePreferences(pointer).getString(INNER_KEY_CODE, null)
        } else {
            prefs.getString(scriptKey(packageName), null)
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * 单次启用检查：remote prefs 优先（框架 daemon，与宿主进程存活无关），Provider 仅兜底。
     *
     * 【F1 修复】UNKNOWN 不再等于"不注入"。
     *
     * 旧实现：remote prefs 读不到 enabled 集合 → 问 Provider → 不可达 → UNKNOWN →
     * 10×3s 后 giveup → **引擎不加载、hook 不安装、脚本不执行**。这就是真机上
     * `Unknown authority ... config_provider` 时"钩子整个死掉"的直接原因，而此刻
     * remote prefs 里的脚本正文可能完好、HookRouter 一个字节都不需要 Provider。
     *
     * 新语义（"只有明确否定才放弃"）：
     *  - 明确 DISABLED（enabled 集合里没有该包，或能连上 Provider 且它说 false）→ 不注入；
     *  - remote prefs 里有该包的**脚本指针/旧键**（= 用户确实给这个包配过脚本）→ 视为 ENABLED，
     *    这是不依赖 Provider 的强证据；
     *  - 其余不可达（UNKNOWN）→ 仍然注入，只是**降级**：没有 Binder 日志/热更通道，
     *    改用 [RemoteConfigWatcher] 轮询控制面；诊断走 record() 落 logcat 与早期缓冲。
     */
    private fun checkTargetEnabled(context: android.content.Context, packageName: String): TargetCheck {
        // 1. 框架远程 prefs 优先（模块侧只读，不依赖宿主进程存活；宿主写、模块读同组同键）
        try {
            val prefs = getRemotePreferences(REMOTE_GROUP)
            val enabledSet = prefs.getStringSet(KEY_ENABLED, null)
            if (enabledSet != null) {
                val hit = enabledSet.contains(packageName)
                record(
                    Log.INFO,
                    "event=target_check_remote pkg=$packageName enabled=$hit",
                )
                return if (hit) TargetCheck.ENABLED else TargetCheck.DISABLED
            }
            // enabled 集合缺失（宿主从未写过/框架未下发）→ 看是否有该包的脚本证据
            if (hasScriptEvidence(prefs, packageName)) {
                record(Log.INFO, "event=target_check_script_evidence pkg=$packageName")
                return TargetCheck.ENABLED
            }
        } catch (t: Throwable) {
            // 框架未下发远程配置/embedded 等：继续走 Provider 兜底
            record(Log.WARN, "event=target_check_remote_failed pkg=$packageName err=${t.message}")
        }

        // 2. Provider 兜底（唯一的"明确否定"来源）
        return try {
            val uri = android.net.Uri.parse("$PROVIDER_URI/scripts")
            val bundle = context.contentResolver.call(
                uri, "is_target_enabled", packageName, null
            )
            when {
                bundle == null -> {
                    record(Log.WARN, "event=provider_no_bundle pkg=$packageName -> degrade_and_inject")
                    TargetCheck.UNKNOWN
                }
                bundle.getBoolean("enabled") == true -> TargetCheck.ENABLED
                else -> TargetCheck.DISABLED
            }
        } catch (e: Exception) {
            // 关键修复：这里不再导向"30 秒后放弃"，而是降级注入（见上方 KDoc）
            record(
                Log.WARN,
                "event=target_check_unreachable pkg=$packageName err=${e.javaClass.simpleName} -> degrade_and_inject",
            )
            TargetCheck.UNKNOWN
        }
    }

    /**
     * 不依赖 Provider 的"用户确实想注入这个包"的证据：脚本指针或旧键存在。
     *
     * 为何可信：宿主只有在用户给该包保存过脚本时才会写这两个键；目标进程启动时读它们
     * 本来就是 loadInitialScript 的第一步。有脚本却没被勾选属于用户在 UI 里删了脚本但
     * 没删目标的边界情况——与"provider 不可达导致全部目标静默不注入"相比，后者的
     * 代价大得多（用户报的正是后者）。
     */
    private fun hasScriptEvidence(prefs: android.content.SharedPreferences, packageName: String): Boolean {
        val pointer = runCatching { prefs.getString(scriptGroupPointerKey(packageName), null) }.getOrNull()
        if (!pointer.isNullOrBlank()) {
            val code = runCatching { getRemotePreferences(pointer).getString(INNER_KEY_CODE, null) }.getOrNull()
            if (!code.isNullOrBlank()) return true
        }
        return !runCatching { prefs.getString(scriptKey(packageName), null) }.getOrNull().isNullOrBlank()
    }

    /**
     * Provider 不可达时的延迟重试（后台线程循环，成功后直接在该后台线程继续初始化链）。
     * 覆盖典型场景：宿主进程冷启动/后台被拉起需要时间；用户随后打开宿主 App 后自动恢复。
     * F2 起初始化链不再回主线程（原 mainHandler.post 会把跨进程 Binder 调用带回主线程）。
     */
    private fun scheduleDeferredInit(targetPackage: String, app: android.app.Application) {
        Thread {
            runDeferredCheckLoop(targetPackage, app)
        }.apply {
            isDaemon = true
            name = "lspfrifa-deferred-check"
        }.start()
    }

    /**
     * S3：快重试（10×3s）耗尽后**不放弃**，转 [SLOW_RETRY_MS] 低频永久重试。
     *
     * 旧实现在此 giveup，日志却写着"宿主恢复后自动重试"—— 那是假的：初始握手失败时没有
     * linkToDeath（无 receiver 即无死亡监听），"宿主恢复"这个事件没有任何事件源会叫醒我们。
     * 于是宿主被清后台 / 用户两分钟后才打开 → 该目标进程此后**永久**无日志、无热更通道，
     * 只能杀进程。退出条件只有进程退出（守护线程）或热重载拆卸（[isAlive] 置 false）。
     */
    private fun runDeferredCheckLoop(targetPackage: String, app: android.app.Application) {
        var attempt = 0
        while (isAlive(targetPackage)) {
            attempt++
            val fast = attempt <= DEFERRED_CHECK_ATTEMPTS
            try {
                Thread.sleep(if (fast) DEFERRED_CHECK_DELAY_MS else SLOW_RETRY_MS)
            } catch (_: InterruptedException) {
                return
            }
            when (checkTargetEnabled(app, targetPackage)) {
                TargetCheck.ENABLED -> {
                    record(Log.INFO, "event=target_check_recovered pkg=$targetPackage attempt=$attempt")
                    // F2：原实现在此 mainHandler.post 回主线程，而初始化链含多次跨进程 Binder 调用
                    // （register_ipc / get_script），会在主线程残留阻塞；现直接在检查线程上继续执行。
                    // 安全性：GumJsBridge 全部 @Synchronized；HookRouter 内部自带 mainHandler 管理
                    // UI 相关投递；TargetIpcServer 无主线程依赖。
                    runInitChain(targetPackage, app)
                    return
                }
                TargetCheck.DISABLED -> {
                    record(Log.INFO, "event=skip_not_selected pkg=$targetPackage (deferred)")
                    return
                }
                TargetCheck.UNKNOWN -> if (attempt == DEFERRED_CHECK_ATTEMPTS) {
                    // 快重试耗尽的转折点：仍区分"宿主不可达/被停用"与"包可见性/未安装"两类根因
                    val providerResolved = runCatching {
                        app.packageManager.resolveContentProvider("$MODULE_PACKAGE.config_provider", 0)
                    }.getOrNull()
                    record(
                        Log.ERROR,
                        "event=target_check_giveup pkg=$targetPackage " +
                            "provider_resolved=${providerResolved != null} " +
                            "sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} " +
                            "-> slow_retry_every_s=${SLOW_RETRY_MS / 1000}",
                    )
                }
            }
        }
    }

    private fun loadInitialScript(context: android.content.Context, packageName: String) {
        // D15 读取链（2026-08-26 三查后冻结）：
        //   1. remote prefs 指针 scriptgroup.<pkg> -> 专属 group 的 code（新格式，永不受他包体积影响）
        //   2. remote prefs 旧键 script.<pkg>（升级前数据，一次性回退）
        //   3. Provider get_script（兜底；仅前两者都不可用时）
        // remote prefs 优先的根因：不依赖宿主进程存活（D4），而 Provider 会受 stopped /
        // 包可见性 / 鉴权等影响（t16/t17 已实证 Unknown authority）。
        val remotePrefs = try {
            getRemotePreferences(REMOTE_GROUP)
        } catch (t: Throwable) {
            null
        }

        // ---- 1. 新格式：指针 -> 专属 group ----
        if (remotePrefs != null) {
            try {
                val pointer = remotePrefs.getString(scriptGroupPointerKey(packageName), null)
                if (!pointer.isNullOrBlank()) {
                    val code = getRemotePreferences(pointer).getString(INNER_KEY_CODE, null)
                    if (!code.isNullOrBlank()) {
                        record(
                            Log.INFO,
                            "event=load_persisted_script pkg=" + packageName +
                                " size=" + code.length + " src=remote_group:" + pointer
                        )
                        if (GumJsBridge.loadScript(code)) {
                            notifyInjectionHint(context, packageName)
                        } else {
                            record(Log.WARN, "event=script_load_failed pkg=" + packageName + " src=remote_group")
                            reportLoadFailure(context, packageName, "remote_group")
                        }
                        return
                    }
                }
            } catch (t: Throwable) {
                record(Log.WARN, "event=script_group_read_failed pkg=" + packageName + " err=" + t.message)
            }
        }

        // ---- 2. 旧键回退（升级前数据） ----
        if (remotePrefs != null) {
            try {
                val legacy = remotePrefs.getString(scriptKey(packageName), null)
                if (!legacy.isNullOrBlank()) {
                    record(
                        Log.INFO,
                        "event=load_persisted_script pkg=" + packageName +
                            " size=" + legacy.length + " src=remote_prefs_legacy"
                    )
                    if (GumJsBridge.loadScript(legacy)) {
                        notifyInjectionHint(context, packageName)
                    } else {
                        record(Log.WARN, "event=script_load_failed pkg=" + packageName + " src=remote_prefs_legacy")
                        reportLoadFailure(context, packageName, "remote_prefs_legacy")
                    }
                    return
                }
            } catch (_: Throwable) {
            }
        }

        // ---- 3. Provider 兜底 ----
        try {
            val uri = android.net.Uri.parse(PROVIDER_URI + "/scripts")
            val bundle = context.contentResolver.call(uri, "get_script", packageName, null)
            val scriptCode = bundle?.getString("script_content")
            if (!scriptCode.isNullOrBlank()) {
                record(
                    Log.INFO,
                    "event=load_persisted_script pkg=" + packageName +
                        " size=" + scriptCode.length + " src=provider"
                )
                if (GumJsBridge.loadScript(scriptCode)) {
                    notifyInjectionHint(context, packageName)
                } else {
                    record(Log.WARN, "event=script_load_failed pkg=" + packageName + " src=provider")
                    reportLoadFailure(context, packageName, "provider")
                }
            } else {
                record(Log.INFO, "event=no_persisted_script pkg=" + packageName + " waiting_for_ipc")
            }
        } catch (e: Exception) {
            record(Log.WARN, "event=load_script_deferred pkg=" + packageName + " err=" + e.message)
        }
    }

    /**
     * t14：冷注入成功 Toast（注入提示开关）。hint 来源=remote prefs（宿主 InjectHintStore.setEnabled
     * 双通道写入；模块只读）；remote 不可读时默认开（与宿主 InjectHintStore.isEnabled() 默认 true 一致）。
     * Toast 必须主线程——本方法可能运行在 lspfrifa-init/后台线程，post 兜底。
     */
    private fun notifyInjectionHint(context: android.content.Context, packageName: String) {
        val enabled = try {
            getRemotePreferences(REMOTE_GROUP).getBoolean(KEY_HINT, true)
        } catch (t: Throwable) {
            true
        }
        if (!enabled) return
        Handler(Looper.getMainLooper()).post {
            try {
                ModuleResources.get(R.string.inject_hint_done, packageName)?.let {
                    Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * D12：脚本加载失败上报。
     *
     * 目标进程不写熔断状态（它读到的 remote prefs 是只读的），只经 Binder 把失败告知宿主；
     * 由宿主累计计数并在达阈时断闸（真正生效的闸供下一次启动读取）。
     * 目标不在线/通道未建立时静默丢弃——宿主会在下次握手时从其日志里重新观察。
     */
    private fun reportLoadFailure(context: android.content.Context, packageName: String, src: String) {
        try {
            val extras = android.os.Bundle().apply {
                putString("src", src)
                putString("reason", "gum_script_load_failed")
            }
            context.contentResolver.call(
                android.net.Uri.parse(PROVIDER_URI + "/scripts"),
                "report_load_failure", packageName, extras,
            )
        } catch (e: Exception) {
            // 宿主不可达（未启动/被停用）：不重试、不阻塞；失败信息仍留在本地 logcat 与早期缓冲
            record(Log.WARN, "event=report_failure_skipped pkg=" + packageName + " err=" + e.message)
        }
    }

    private fun registerBinderToHost(
        context: android.content.Context,
        packageName: String,
        server: TargetIpcServer,
    ) {
        try {
            // 首次调用必须抛出异常以进入分类（retry 路径用 registerIpcCall 静默版）
            val bundle = android.os.Bundle().apply {
                putBinder("ipc_binder", server.asBinder())
                processNameOf(context)?.let { putString(KEY_PROCESS_NAME, it) }
            }
            context.contentResolver.call(
                android.net.Uri.parse("$PROVIDER_URI/scripts"),
                "register_ipc", packageName, bundle
            )
            record(Log.INFO, "event=binder_handshake_ok pkg=$packageName")
        } catch (e: Exception) {
            // t17：错误分类 + 可操作提示（单次日志，不刷屏）
            val message = e.message ?: ""
            record(
                Log.WARN,
                when {
                    message.contains("Unknown authority", ignoreCase = true) ->
                        "event=binder_handshake_deferred pkg=$packageName err=${e.message} " +
                            "[可操作] 模块 App 可能处于停止/被清理状态：请打开 LSPFRIFA 应用一次，等待自动重连；" +
                            "若打开后仍失败：目标 App 可能无 provider 可见性（结构性；见 provider_probe 信息记录）"
                    e is SecurityException ->
                        "event=binder_handshake_denied pkg=$packageName err=${e.message} [鉴权] Binder 通道被拒绝"
                    else -> "event=binder_handshake_deferred pkg=$packageName err=${e.message}"
                }
            )
            // t17-P0 探针（仅失败分支执行，单次）：provider_probe——**信息性记录**，不构成根因判定。
            // 【cap 修正 2026-08-26】getPackageInfo/resolveContentProvider/getApplicationInfo 均为 query
            //   门控（package visibility）API：目标 App 无 <queries> 声明时 visible=N 是"必然出现"的结果，
            //   无论真实根因如何——故本探针三值（visible/stopped/pkgVer）仅如实记录、供人工交叉；
            //   真判定路径 = 用户实验（打开模块 App → 重启目标进程 → binder_handshake_ok? 停表判定 R2；
            //   仍失败且 stopped=false → R1/R3 方向，可见性字段此时才有辅助参考意义——仍属间接证据）。
            //   此外 FLAG_STOPPED 仅在 filtered API 全部通过（visible=Y）时才有意义。
            val probe = runCatching {
                val pm = context.packageManager
                val api = pm.getApplicationInfo(MODULE_PACKAGE, 0)
                val prov = pm.resolveContentProvider("$MODULE_PACKAGE.config_provider", 0)
                val pkg = pm.getPackageInfo(MODULE_PACKAGE, 0)
                "visible=Y prov=${prov?.authority} " +
                    "stopped=${(api.flags and android.content.pm.ApplicationInfo.FLAG_STOPPED) != 0} " +
                    "pkgVer=${pkg.versionName}"
            }.getOrElse { e -> "visible=N(${e.javaClass.simpleName})" }
            record(Log.WARN, "event=provider_probe(info) pkg=$MODULE_PACKAGE $probe")
            // t17：自动恢复握手（有限重试 10×3s）。与 TargetIpcServer 内宿主死亡重连彼此独立：
            // 本路径仅在【初始注册失败】时启动——此时 logReceiver 尚未建立、hostDeathRecipient
            // 不会触发（无 receiver 即无死亡监听），因此不存在重复触发；两者并行安全：
            // 重连成功后目标侧 registerLogReceiver 重新链接死亡监听，此后切换为宿主死亡重连路径。
            // 降噪：重试期间每轮静默（仅初始分类 WARN 一次 + 成功 INFO / giveup WARN 一次）。
            scheduleBinderReconnect(context, packageName, server)
        }
    }

    /** 单次 register_ipc 调用（失败不抛——结果由调用方处理；重试路径静默）。 */
    private fun registerIpcCall(context: android.content.Context, packageName: String, server: TargetIpcServer): Boolean {
        return try {
            val bundle = android.os.Bundle().apply {
                putBinder("ipc_binder", server.asBinder())
                processNameOf(context)?.let { putString(KEY_PROCESS_NAME, it) }
            }
            context.contentResolver.call(
                android.net.Uri.parse("$PROVIDER_URI/scripts"),
                "register_ipc", packageName, bundle
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    /** t17/S3：初始注册失败后的重试（10×3s 快重试后转 60s 永久低频重试，守护线程）；
     *  用户打开模块 App 后自动恢复在线。旧实现 30 秒后 giveup，本代次永久失联
     *  （2026-11-07 真机诊断：目标错过 30 秒窗口后，再打开宿主也永远连不上，只能杀进程）。 */
    private fun scheduleBinderReconnect(
        context: android.content.Context,
        packageName: String,
        server: TargetIpcServer,
    ) {
        Thread {
            var attempt = 0
            try {
                // F9：热重载拆卸后旧代次的握手线程必须自己停，不能再把旧 Binder 注册回宿主
                while (isAlive(packageName)) {
                    attempt++
                    val fast = attempt <= DEFERRED_CHECK_ATTEMPTS
                    Thread.sleep(if (fast) DEFERRED_CHECK_DELAY_MS else SLOW_RETRY_MS)
                    if (registerIpcCall(context, packageName, server)) {
                        record(Log.INFO, "event=binder_handshake_recovered pkg=$packageName attempt=$attempt")
                        return@Thread
                    }
                    if (attempt == DEFERRED_CHECK_ATTEMPTS) {
                        // 快重试耗尽的转折点：转低频永久重试，不是放弃（与 runDeferredCheckLoop 的 S3 修复同构）
                        record(
                            Log.WARN,
                            "event=binder_reconnect_slow pkg=$packageName " +
                                "-> slow_retry_every_s=${SLOW_RETRY_MS / 1000}",
                        )
                    }
                }
            } catch (_: InterruptedException) {
                return@Thread
            }
            // 拆卸导致的退出不是"放弃"：别把热重载的静默收尾报成失败
        }.apply {
            isDaemon = true
            name = "lspfrifa-binder-reconnect"
        }.start()
    }
}