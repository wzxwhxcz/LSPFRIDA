package com.bail.lspfrifa.ipc;

/**
 * 目标进程 → 宿主的日志上行回调。
 *
 * oneway（本次修复）：调用点在目标进程的 GumJS 泵线程 / LSPlant 拦截线程上，
 * 非 oneway 的同步跨进程调用会让目标进程**等宿主处理完**才继续——宿主卡顿（主线程阻塞、
 * 高频日志）会直接拖停目标 App 的 JS 引擎与业务方法。日志是可丢的观测数据，
 * 用 oneway 换取目标进程永不被宿主拖住。
 */
oneway interface ILogReceiver {
    /**
     * 目标进程向宿主 UI 实时流式回传 GumJS 日志
     */
    void onLog(String packageName, String message);
}
