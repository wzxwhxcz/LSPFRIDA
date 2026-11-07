# 跨进程三平面（CONFIG / PUSH / LOG）

宿主 App 与目标进程之间只有三条通道。重构的目标是：**把 ContentProvider 压缩到一个用途**
（实时日志），其余全部改由 libxposed 102 自带的原语承担。

## 1. CONFIG（宿主 → 目标，耐久、读写频繁）

- 载体：libxposed remote prefs。线上只有一种存储，读写两端都通过框架。
  宿主 `io.github.libxposed.service.XposedService.getRemotePreferences(group)` 返回可写的
  `RemotePreferences`（`edit()` / `commit()`）；目标 `io.github.libxposed.api.XposedInterface
  .getRemotePreferences(group)` **只读**（因此"自断闸"必须由宿主代写）。
- 内容（组 `lspfrifa_config`，`ipc/ScriptStore.kt:39`）：启用集合 `enabled`、`hint_inject`、`rev.<pkg>`
  控制面代次（`ScriptStore.bumpRev`）、`unload.<pkg>` 停止标记（与 rev 同一次 commit 写入，
  所以"停"不会和"热更"错配）、`circuitOpen.<pkg>` 熔断闸、`scriptgroup.<pkg>` 指针。
- 脚本正文**不进**这个小分组：它在每目标独立组 `lspfrifa_s_<pkgSafe>`（`ScriptStore.kt:107`，
  `code` / `modules`），由 `scriptgroup.<pkg>` 指针引用。原因（`ScriptStore.kt:15-22`）：remote prefs
  每次读写都整体搬运一个组，正文与开关同组会随目标数量线性撑爆单次约 1MB 的 Binder 事务。
- 目标侧读取：`xposed/RemoteConfigWatcher.kt`。
- 这条平面**不依赖 ContentProvider**。

## 2. PUSH（宿主 → 目标，即时通知，无数据体）

- 载体：`XposedService.hotReloadModule(target, extras, callback)` → 目标
  `XposedModuleInterface.onHotReloading(param)` / `onHotReloaded(param)`。
- extras 契约（两端字面量必须逐字一致）：`lspfrifa.action` = `reload` | `stop`，
  `lspfrifa.rev` = long 代次。宿主常量 `ipc/IpcManager.kt:28-31`，目标常量
  `xposed/LSPFRIFAModule.kt:120-123`（`KEY_ACTION` / `KEY_REV` / `ACTION_RELOAD` / `ACTION_STOP`）。
- 语义（上游 javadoc 契约，不是"设个标志位"）：`onHotReloading` 返回 `true` 即声明旧代次可退役，
  因此它必须做**真拆卸**——停轮询线程、`unhookAll()`、卸 GumJS 引擎、清掉旧代次的
  messageCallback / syncHandler，再用 `setSavedInstanceState(App)` 交棒；
  `onHotReloaded` 里释放旧 hook 句柄并从 CONFIG 面重建（热重载后框架**不会**重放
  package 生命周期回调，所以这是"已过 Application 阶段"的唯一补跑入口）。
- 现状：发送端两个 action 都已实现（`IpcManager.hotReloadTarget(action = ...)`），
  但当前 UI 只用到默认的 `reload`（`hotReloadStaleTargets`）。**"停止"目前仍走 CONFIG 面的
  `unload` 标记**；`PUSH action=stop` 是保留通路，不是已完成的功能。
- 为什么不能取代轮询：框架可能返回 `HOT_RELOAD_UNSUPPORTED` / `FAILED`，目标也可能没在跑。

## 3. LOG（目标 → 宿主，高频、可丢）

- 载体：AIDL Binder。目标实现 `IScriptExecutor`，宿主实现 `ILogReceiver`。
  `ILogReceiver` 是 **`oneway`**：调用点在目标进程的 GumJS 泵线程 / LSPlant 拦截线程上，
  同步跨进程调用会让宿主卡顿直接拖停目标 App 的 JS 引擎。
- 交付方式：目标经 ContentProvider `register_ipc` 把 `IScriptExecutor` Binder（extras
  `ipc_binder`）交给宿主，同时带上 `process_name`（完整进程名 `pkg` 或 `pkg:proc`）。
  **这是唯一保留的 ContentProvider 依赖**——libxposed 102 两侧的 `openRemoteFile` /
  `listRemoteFiles` 都是只读，目标无法写一个宿主能读的文件，也没有任何目标→宿主回调。
- 宿主侧不做阻塞：`IpcManager.logReceiverStub` 只入队（`LogStore.append` 是非阻塞
  `offer`，单写线程落盘），UI 扇出是内存列表 + 节流重组。
- 多进程：宿主注册键 = 主进程用包名、子进程用完整进程名（`IpcManager.targetKey`），
  否则多进程目标的后到进程会静默覆盖前一个。

## 保底路径

CONFIG 面的 `rev` 轮询（活跃 1s / 空闲 5s，`RemoteConfigWatcher`）是保证可达的路径；
PUSH 只是把"最多等 1 秒"降到"立刻"。去掉轮询会让不支持热重载的框架下模块完全失控。
