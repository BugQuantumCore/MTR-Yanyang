# MTR-Yanyang 4.1.0-beta-2.yanyang.32

- 渲染根因：原版实体着色器（含 Beryl `entity.vsh`）的 `fog_distance(Position)` 读取原始顶点坐标；MTR 静态 VBO 使用锚点/模型相对坐标并经 GPU model-view 平移，区域共享轨道批次坐标可达数百格，`linear_fog` 将轨道颜色替换为雾色（白天天蓝、夜晚暗红棕）。修复：`MainRenderer.renderModelEntries` 直接 VBO 绘制前后保存并抑制/恢复着色器雾（1.21.4 `FogParameters`，1.21.1 `setShaderFogStart/End`），覆盖 GL 与 Beryl 路径。
- AI 乘客重构：新增真实 `mtr:passenger` 实体（`PassengerEntity extends PathfinderMob`，0.6×1.8 原版生物碰撞箱，`PassengerEntityTypes` 跨 Fabric/NeoForge 注册实体与属性，不存档、不自然消失）。`ServerAiPassengerManager` 每 2 tick 获取 TSC 快照并在服务端解析闲逛/步行/站台等待/车载落点，步行实体通过原版物理行走（真实重力、碰撞、转向、跳台阶）并由实际位移驱动 `walkAnimation`；车载实体无重力插值随车并抑制行走动画。
- 新增 `PassengerRenderer`：`PlayerModel` + `PassengerSkinManager` 皮肤，1.21.1 与 1.21.4 分别适配渲染 API，肢体动画由 `walkAnimation` 驱动。
- 清理：删除全部旧 `minecraft:player` AI 乘客实现、渲染合成、伪玩家工厂、`PassengerCollisions` 注入与 `PlayerListAccessor` 混入；`RenderVehicles` 仅渲染真实玩家；碰撞由实体自身碰撞箱提供。新增 `entity.mtr.passenger` 语言键与 `PassengerEntityDefinitionTest`。
- 验证：本地 1.21.1/1.21.4 Fabric 编译与定向单测通过；1.21.1 Fabric 实机在 OpenGL 与 VulkanMod+Beryl 下验证轨道颜色、`mtr:passenger` 生成/追踪/行走动画与碰撞尺寸正常；CI 四目标构建与测试校验。

详见 `CHANGELOG.md` 与 `docs/RELEASE_yanyang.32.zh-CN.md`。
