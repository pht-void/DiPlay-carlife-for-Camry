---
status: accepted
---

# CarLife 使用默认进程，CarPlay 使用独立进程

保留单 APK。CarLife SDK、投屏页、基础服务、无线直连、热点和 USB 共用应用默认进程及同一个 SDK 实例。CarPlay 投屏页、会话服务、控制器与音视频处理运行在 `:carplay` 进程。

## 原因

CarLife SDK 2.2.2 在 `CarLife.init()` 中比较当前进程名与应用包名。使用 `:carlife` 会触发 `IllegalAccessException`，同时阻断无线与 USB 初始化。将 CarPlay 移出默认进程，既满足 SDK 初始化条件，又能隔离两个协议的运行时故障。代价是主界面与 CarPlay 的会话控制需要跨进程协调。

## 迁移约束

- 以 SDK 成功初始化且接收器可用作为 CarLife 就绪条件。每次重新进入协议都检查所需服务，覆盖进程仍存活、服务已停止的情况。
- 主界面切换协议前等待原会话实际释放。停止请求携带目标会话、请求编号和截止时间，迟到的命令或回执只能作用于对应的会话。进程内单例为空只能说明本进程没有实例。
- 前后台切换、断开、方向盘按键、音量、地图和 HUD 都要核对实际会话归属。跨进程状态暂时不可读时，区分“状态未知”和“用户尚未选择协议”。
- 先锋 Root 服务沿用 `PioneerRootSession` 和 `PioneerRootSessionHelper`。服务通过 `owner.lock` 和调用进程 PID 校验所有者，两个协议须通过同一所有者协调请求。保留原有鉴权、取消和超时机制。

## 验收

检查最终 APK 的进程声明，并在运行时核对进程名、SDK 初始化结果、实际出帧及后台重连。覆盖无线直连 → CarPlay → 无线直连，分别验证原进程存活和进程重建。另测 CarPlay 进程意外结束及旧停止命令迟到，确认新会话仍可使用。

实施前的版本 `33f1bd81` 将 CarLife 放入 `:carlife`。本记录描述目标架构。CarLife 内部的传输切换见 [USB 抢占与无线恢复](0002-carlife-usb-handoff.md)。
