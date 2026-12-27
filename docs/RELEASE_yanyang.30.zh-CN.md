# MTR-Yanyang 4.1.0-beta-2.yanyang.30

适用：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。完整说明见 `CHANGELOG.md`，摘要如下。

## Sodium：列车模型面错位、异常拉伸

- 根因：yanyang.29 `StoredVertexCapture` 让 Blockbench 模型的捕获消费者同时实现 Sodium `VertexBufferWriter`，命中 `CubeMixin` → `EntityRenderer.renderCuboid` 优化路径。该路径把顶点存入静态共享数组（仅渲染线程安全），而 `StoredVertexData.write` 在模型加载 worker 线程并发调用 `ModelPart.render`，写入竞态破坏位置/UV/法线，表现为模型面错位和被异常拉伸；同时硬编码了 Sodium 36 字节 `EntityVertex` 布局。
- 修复：删除 `StoredVertexCapture.java`，恢复每次调用独立的 `StoredVertexConsumer`（原版逐顶点 `Cube.compile`，无共享状态、无 Sodium 版本耦合）。

## VulkanMod（Beryl）：轨道颜色错误

- 根因：`EXTERIOR` 轨道几何按真实世界光烘焙，站台 block=15；Beryl 实体着色器把 block nibble 当作附加暖色自发光（约 `2*(block/16)^2*(1,0.7,0.5)`，1.76 倍），轨道过曝并丢失材料颜色。
- 修复：`BakedRailRenderer` 的 3D 轨道与默认轨道 quads、`RenderRails` 的动态 `NORMAL` 轨道表面均通过 `VulkanCompat.capBlockLightForBeryl` 截断 block nibble；天空光与昼夜/隧道衰减保留，非 Beryl 透传。

## Radiance：游戏无法启动

- 根因：`hs_err_pid22464.log` 为 `EXCEPTION_UNCAUGHT_CXX_EXCEPTION`，位于 Radiance `core.dll`（`OpenGLUiProxy.completeResize` 等）；模块列表显示 Zulu JDK `bin\msvcp140.dll`（575,056 B，旧版）遮蔽 `System32\msvcp140.dll`（652,136 B，新版），与 Radiance 所需 MSVC v14 运行时 ABI 不匹配。非本模组代码问题，且旧 DLL 在 JVM 启动时已加载，无法在进程内替换。
- 处理：关闭游戏与启动器，将所用 JDK `bin` 下的 `msvcp140.dll`、`vcruntime140.dll`、`vcruntime140_1.dll` 重命名为 `*.bak`（或更新 JDK / 安装最新 Microsoft Visual C++ v14 x64 Redistributable）后重启。模组在客户端初始化时输出对应诊断日志与操作说明（`VulkanCompat.warnIfRadianceJdkRuntimeShadowed`）。

## AI 乘客：与普通玩家一致

- 客户端 `AiPassengerEntity`：普通 0.6×1.8 碰撞箱、可拾取/可推动、显示名牌；由原版 `PlayerRenderer` 绘制玩家模型与皮肤；不再手工更新 `walkAnimation`。TSC 位姿在渲染帧只写入待处理目标，每个客户端 tick 一次性通过原版 `lerpTo`/`lerpHeadTo` 与逐 tick `deltaMovement` 应用，由 `RemotePlayer.tick` → `calculateEntityAnimation` 生成与普通远程玩家相同的行走动画（`min(distance*4, 1)`、0.4 平滑）。首次出现/远距离瞬移直接定位并清除插值状态。
- `RenderPassengers` / `RenderVehicles`：不再为 AI 乘客调度 MTR 自定义模型绘制（仅同步位姿；实体注册失败时保留回退），避免重复绘制。
- 服务端伪玩家（Fabric/NeoForge `FakePlayer` 子类，真实 `ServerPlayer` / `minecraft:player`）：每 tick 调用 `ServerPlayer#doTick()` 运行原版玩家物理、碰撞、台阶、重力、推动与行走动画；由相邻快照目标差计算每 tick 速度并做位置修正/瞬移回退；地面乘客正常落地，车载乘客禁重力；不广播、不存档、自动清理。

## 验证与限制

- 本地：全部修改 Java 通过 java-parser 语法校验与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验。
- CI 四目标构建、七平台原生构建与发布资产校验确认编译与打包。
- 未在 Minecraft 客户端/服务端实机测试；Radiance 需按上述步骤修复 JDK 运行时；服务端伪玩家坐标为不含客户端地面扫描的近似值（每维度最多 64 名/96 格范围）。
