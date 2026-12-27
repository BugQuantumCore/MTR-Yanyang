# MTR-Yanyang 4.1.0-beta-2.yanyang.30

- Sodium 列车模型面错位/拉伸：根因是 yanyang.29 的 `StoredVertexCapture` 让模型捕获消费者实现 Sodium `VertexBufferWriter`，进入 `CubeMixin`/`EntityRenderer.renderCuboid` 优化路径；其静态共享顶点 scratch 数组被模型加载 worker 线程并发写入而互相踩踏，且实现硬编码了 Sodium 36 字节顶点布局。现删除该捕获代理，恢复每次调用独立的原版逐顶点捕获（线程安全、无 Sodium 版本耦合）。
- VulkanMod（Beryl）轨道颜色异常：Beryl 实体着色器把打包光照的 block nibble 当作暖色自发光（block=15 时约 1.76 倍），轨道按真实世界光烘焙后在站台过曝并偏色。`BakedRailRenderer` 的 3D 轨道模型、默认轨道面以及 `RenderRails` 动态轨道面现统一经 `VulkanCompat.capBlockLightForBeryl` 截断 block nibble，保留天空光与昼夜/隧道衰减；非 Beryl 环境透传。
- Radiance 无法启动：JVM 崩溃为 Radiance 原生 `core.dll` 内未捕获 C++ 异常（`OpenGLUiProxy.completeResize` 等），根因是 Zulu JDK `bin` 自带旧版 `msvcp140.dll`（575 KB）遮蔽 System32 新版（652 KB），与 Radiance 依赖的新版 MSVC v14 运行库 ABI 不匹配。该 DLL 在进程启动时已加载，模组无法在进程内替换：请将 JDK `bin` 下 `msvcp140.dll`、`vcruntime140.dll`、`vcruntime140_1.dll` 重命名为 `*.bak`（或更新 JDK / 安装最新 VC++ v14 x64 Redistributable）后重启。另新增启动诊断：检测到 Radiance 且 JDK 运行时被遮蔽时输出修复指引。
- AI 乘客：改为与普通玩家一致的实体行为。客户端 `AiPassengerEntity` 不再隐藏原版渲染、不再覆盖可拾取/可推动/名牌等属性；TSC 目标位姿每帧只记录，每个客户端 tick 一次性经原版 `lerpTo`/`lerpHeadTo` 与逐 tick `deltaMovement` 应用，由原版 `RemotePlayer.tick` 的 `calculateEntityAnimation` 驱动 `walkAnimation`（标准 `min(distance*4, 1)` 与 0.4 平滑）；由原版玩家渲染器绘制普通玩家模型/皮肤/名牌。服务端伪玩家每 tick 执行 `ServerPlayer#doTick()` 的原版玩家物理/碰撞/推动/行走动画，并按快照目标速度驱动移动。移除了 MTR 对 AI 乘客的重复模型绘制（保留注册失败回退）。

详见 `CHANGELOG.md` 与 `docs/RELEASE_yanyang.30.zh-CN.md`。
