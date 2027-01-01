# MTR-Yanyang 4.1.0-beta-2.yanyang.32

适用：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。完整说明见 `CHANGELOG.md`，摘要如下。

## 渲染修复：静态模型雾距离错误

- 根因：原版实体着色器（及 Beryl `entity.vsh`）的 `fog_distance(Position)` 直接把顶点 `Position` 当成相机距离；MTR 静态 VBO 使用模型/锚点相对坐标并由 GPU model-view 平移，区域共享轨道批次的顶点坐标可达数百格，导致 `linear_fog` 将轨道颜色替换成雾色（白天天蓝、夜晚暗红棕）。
- 修复：`MainRenderer.renderModelEntries` 在直接 VBO 绘制前后保存/抑制/恢复着色器雾（1.21.4 用 `FogParameters`，1.21.1 用 `setShaderFogStart/End`），覆盖普通 GL 与 Beryl/着色管线路径；其他地形与实体雾不受影响。

## AI 乘客重构为真实 `mtr:passenger` 生物

- 新增 `PassengerEntity extends PathfinderMob`：`0.6×1.8`、眼高 `1.62` 的原版生物碰撞箱，不自然消失、不存档、无 AI goals；`PassengerEntityTypes` 跨 Fabric/NeoForge 注册 `mtr:passenger` 及属性。
- `ServerAiPassengerManager` 改为生成并驱动真实实体：服务端线程按 TSC 快照解析闲逛/步行/站台等待/车载落点并做地面扫描；步行实体经原版物理（`zza`/`setSpeed`、重力、碰撞、转向、跳台阶）移动，`walkAnimation` 由实际逐 tick 位移通过 `calculateEntityAnimation` 驱动；车载实体无重力、按快照速度插值跟随并抑制行走动画。
- 新增 `PassengerRenderer`：使用 `PlayerModel` + `PassengerSkinManager` 皮肤渲染，1.21.1 为 `MobRenderer<PassengerEntity, PlayerModel<PassengerEntity>>`，1.21.4 使用 `PlayerRenderState` 子类与 `extractRenderState`；肢体动画直接来自 `walkAnimation`。
- 删除旧 `minecraft:player` 伪乘客/客户端合成方案（`AiPassengerEntity*`、`Fabric/NeoForgeAiPassengerPlayer`、`AiPassengerServerPlayer`、`PlayerListAccessor`、`RenderPassengers`、`PassengerModelRenderer`、`PassengerRenderCache`、`PassengerCollisions` 及相关混入），`RenderVehicles` 只保留真实玩家渲染；碰撞统一由实体 `0.6×1.8` 碰撞箱提供。

## 验证

- 本地 1.21.1-fabric、1.21.4-fabric `compileJava` 通过；`PassengerEntityDefinitionTest` 两目标通过；全量测试仅 Windows 既有 `WrxRegionTest` 内存映射删除失败。
- 本地 1.21.1 Fabric 实机验证 OpenGL 与 VulkanMod+Beryl：轨道颜色正常，`mtr:passenger` 实体正常生成、追踪、渲染并显示行走/转身动画，日志无异常。
