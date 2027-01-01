# Changelog

Concise, newest first. Tag scheme changed at `4.1.0-beta-2.yanyang.4` (previously `YYMTR-4.1.0-beta.N`); the jars are drop-in upgrades of one another.

## 4.1.0-beta-2.yanyang.32 (2027-01-01)

针对“轨道在渲染中仍呈天空蓝/暗红色”以及“AI 乘客仍使用 `minecraft:player`、移动时缺少自然肢体动画”的要求，定位并修复了静态模型雾色覆盖根因，并将 AI 乘客完整重构为真实 `mtr:passenger` 生物。

### 渲染根因：实体着色器的雾距离读取的是非相机相对顶点坐标

- 原版实体着色器（以及 Beryl 的 `entity.vsh`）通过 `fog_distance(Position)` 直接把顶点 `Position` 属性当作相机空间距离。MTR 的静态模型 VBO 存的是模型/锚点相对坐标，再由 GPU model-view 矩阵平移到世界位置：普通小模型坐标只有几格而未暴露，但区域共享的批量轨道顶点坐标可达数百格（并带世界 Y 偏移），`linear_fog` 因此把整条轨道颜色替换为雾色——白天雾色 `#b5d1ff` 使轨道呈天蓝色、只剩深色枕木缝隙，夜晚呈暗红棕色。这不是光照/贴图/顶点数据错误（诊断中顶点位置、UV、烘焙光照与纹理采样均正确）。
- 修复：`MainRenderer.renderModelEntries` 在直接 VBO 绘制（覆盖普通 GL 与 Beryl/着色管线路径）前保存当前雾参数并将雾起止设为极大值（1.21.4 使用 `FogParameters` 替换 `RenderSystem.getShaderFog()`，1.21.1 使用 `getShaderFogStart/End` + `setShaderFogStart/End`），绘制结束后在 `finally` 中恢复，保证其他实体/地形雾不变。MTR 静态模型本来也未按世界距离做雾化，该修复使实际渲染与既有表现一致。
- 已清除排查期间加入的全部临时诊断日志/代码。本地 1.21.1 Fabric 实测：OpenGL 与 VulkanMod+Beryl（`shadersOn=true`）下轨道颜色均恢复正常灰黑外观，列车、站台与乘客渲染正常。

### AI 乘客重构为 `mtr:passenger` 实体

- 新增 `org.mtr.entity.PassengerEntity extends PathfinderMob`：真实生物实体，`MobCategory.MISC`，尺寸 `0.6 × 1.8`、眼高 `1.62`（与玩家一致但为原版生物碰撞箱）；`createAttributes()` 注册正常生命值/移动速度/台阶高度；无 AI goals，`removeWhenFarAway=false`、`requiresCustomPersistence=true`、`noSave` + `shouldBeSaved=false`，不会自然消失或写入存档。
- 新增 `PassengerEntityTypes` 与 `RegistryServer.registerEntityType/registerEntityAttributes`：Fabric 直接注册实体类型与 `FabricDefaultAttributeRegistry`；NeoForge 通过 `MTRNeoForge.ENTITY_TYPES` 与 `EntityAttributeCreationEvent` 注册；实体 ID 为 `mtr:passenger`。
- 重写 `ServerAiPassengerManager`：每 2 tick 在模拟器线程生成轻量快照，服务端线程对每个目标执行与旧客户端渲染一致的落点算法（原地闲逛连续轨迹、步行段路径插值、站台旁地面扫描、车载按车厢位置确定性偏移），每 tick 驱动实体移动。步行乘客通过原版 `zza`/`setSpeed` 行走输入、平滑转向与受阻跳台阶经 `LivingEntity#travel` 移动（真实重力、方块碰撞、摩擦、推动），由原版 `calculateEntityAnimation` 依据**实际逐 tick 位移**更新 `walkAnimation`；车载乘客禁用重力并按相邻快照速度逐 tick 插值跟随车辆，同时通过同步的 `onVehicle` 标志抑制“原地跑步”行走动画。
- 新增 `PassengerRenderer`（Fabric/NeoForge 客户端注册）：1.21.1 使用 `MobRenderer<PassengerEntity, PlayerModel<PassengerEntity>>`；1.21.4 新增 `PlayerRenderState` 子类并在 `extractRenderState` 中启用皮肤各层，使用 `PlayerModel` 渲染。模型使用 `PassengerSkinManager` 的确定性皮肤，肢体/手臂/头部动画由同一 `walkAnimation` 驱动的 `PlayerModel#setupAnim` 产生，站立、转身、行走减速均平滑连贯；实体名牌与本地化键 `entity.mtr.passenger` 已添加。
- 移除旧 `minecraft:player` 方案：删除 `AiPassengerEntity`、`AiPassengerEntityManager`、`FabricAiPassengerPlayer`、`NeoForgeAiPassengerPlayer`、`AiPassengerServerPlayer`、`PlayerListAccessor`、`RenderPassengers`、`PassengerModelRenderer`、`PassengerRenderCache`、`PassengerCollisions` 及 `RenderVehicles` 中的 AI 乘客绘制分支；移除混入中的乘客碰撞箱注入（`LevelEntityCollisionsMixin` 仅保留列车碰撞箱）与服务器伪玩家工厂；客户端不再从渲染帧合成实体，直接渲染服务端通过原版追踪同步的真实 `mtr:passenger`。

### 验证

- 本地 `1.21.1-fabric` 与 `1.21.4-fabric` 均 `compileJava` 通过（1.21.4 的 `FogParameters`、`PlayerRenderState`、`WalkAnimationState.update(float,float,float)`、`getMinY/getMaxY` 差异以 Stonecutter 条件处理）。
- 新增 `PassengerEntityDefinitionTest`（尺寸与速度常量），Fabric 两目标定向测试通过；全量单元测试仅 Windows 下既有 `WrxRegionTest` 因内存映射文件删除语义失败（与本次改动无关）。
- 本地 Minecraft 1.21.1 Fabric 实机验证（OpenGL 与 VulkanMod 0.6.7 + Beryl 0.2.0-alpha 两种环境）：传送至含 220 名乘客的居住区后正常生成并追踪 `mtr:passenger` 实体（上限 64），可见玩家皮肤人形模型、名牌“Passenger_… / 乘客”、持续行走/转身与姿态变化；日志无异常；轨道在两种渲染器下颜色正常。

## 4.1.0-beta-2.yanyang.31 (2027-01-01)

针对 yanyang.30 发布后 VulkanMod/Beryl 下轨道与模型颜色/亮度仍不正确的问题，从全仓库重新核对光照编码、着色路径与资源引用，定位到 Beryl 光照兼容层把 block/sky 两个光照 nibble 写反的根本缺陷并修复。

### 根本原因：打包光照的 block/sky nibble 顺序颠倒

- Minecraft 1.21.1 与 1.21.4 的 `LightTexture.pack(blockLight, skyLight)` 实际为 `blockLight << 4 | skyLight << 20`：**block 光在 bits 4-7，sky 光在 bits 20-23**（`LightTexture.block()` 取 `>> 4`，`LightTexture.sky()` 取 `>> 20`；`VertexConsumer.setLight`/`BufferBuilder` 按小端写入 `UV2`，Beryl `entity.vsh`/`block.vsh` 用 `UV2.x`（block）产生暖色自发光、`UV2.y`（sky）计算环境光与 GGX 太阳/阴影门控）。
- `VulkanCompat` 及此前多个版本把两个 nibble 当成相反的（注释与掩码均写反）：
  - `capBlockLightForBeryl(0xF000F0)` 实际输出 `0x004000F0` = `pack(15, 4)`，而不是 `pack(4, 15)`：真正会发光的 block 光仍为 15（1.76× 暖色过曝），真正承担环境/太阳/阴影的 sky 光反被压到 4，轨道与模型因此仍偏色、发红发亮且缺少正常明暗。
  - `staticModelBakedLight(false)` 同样烘焙 `4 << 20 | 0xF0 = pack(15, 4)`；所有 EXTERIOR 静态模型（列车外壳、车门、标牌等）在 Beryl 下都带最大 block 自发光与几乎为零的 sky 光。
  - `overlayLightForBeryl` 把 block 上限 8 作用于 sky、sky 上限 11 作用于 block，输出 `pack(11, 8)` 而非 `pack(8, 11)`，轨道工具预览色调与亮度错误。
  - `MainRenderer` 在 `CapturedModelLight.toPackedLight` 之前调用 Beryl 截断，使 raw 0-15 亮度输入完全绕过上限（截断看到的是 `raw >> 20 == 0`）；`renderModel` 的 legacy 亮度也没有在公共入口归一化，plain GL 的 `lightVariant` 会把这些值当作 packed 使用。

### 修复内容

- 新增 `src/main/java/org/mtr/client/BerylLight.java`：封装与 `LightTexture.pack/block/sky` 位级一致的 `pack/block/sky`、`capBlockLight`（仅截断 block nibble）、`clampLight`（分别截断 block/sky）与 `staticExteriorLight()`（`pack(4, 15)`），并集中定义各上限常量。
- `VulkanCompat`：`capBlockLightForBeryl`、`overlayLightForBeryl`、`staticModelBakedLight` 全部委托 `BerylLight`；修正 block/sky 掩码与相关文档，公开常量保持兼容。
- `MainRenderer`：`renderModel` 入口统一做一次 `CapturedModelLight.toPackedLight(light)` 归一化（idempotent），所有下游（light variant、captured replay、native 亮度、Beryl 截断）只处理 packed 值；两处 captured/batched 光照改为先转换再截断。
- `BakedRailRenderer`：3D 轨道与默认轨道烘焙统一 `capBlockLightForBeryl(toPackedLight(light))`，使用修正后的 block 截断。
- `src/test/java/org/mtr/client/BerylLightTest.java`：穷举 256 组 block/sky，对每个值校验 `BerylLight.pack/block/sky` 与 `LightTexture.pack/block/sky` 完全一致；校验 block 截断不改变 sky/其他位、overlay 截断分别为 block≤8/sky≤11、EXTERIOR 烘焙为 `pack(4,15)` 且自发光因子 < 0.13。
- 全仓库复核其他 `>> 20`/`<< 20`/`>> 4` 光照运算：仅 `VulkanCompat` 存在该位序假设；`PositionAndRotation.getDarkenedLightLevel`、`CapturedModelLight`、`RenderRails`、`RenderVehicles`、`PassengerModelRenderer` 等调用点均通过 `LightTexture.pack/block/sky` 或修正后的 helper 处理。

### 验证

- 本地以命名映射 1.21.1 客户端 jar 直接编译并运行 `BerylLightCheck`：256 组 nibble 全部通过；`staticExteriorLight = 0x0F000040`（旧实现为 `0x004000F0`），`capBlockLightForBeryl(FULL_BRIGHT) = 0x0F000040`（旧实现 `0x004000F0`）。
- 修改 Java 通过 java-parser 语法校验及 Stonecutter 1.21.1/1.21.4 双目标预处理校验；单元测试随 CI 四目标 `Build 1.21.x` 运行。

## 4.1.0-beta-2.yanyang.30 (2026-12-27)

依据 Minecraft 1.21.1 Fabric 下 VulkanMod、Sodium、Radiance 三次实测日志与 JVM 错误报告（`hs_err_pid22464.log`）定位并修复渲染兼容问题；AI 乘客改为与普通玩家一致的实体行为（碰撞箱、原版玩家渲染与行走动画、按 tick 的移动与速度）。

### Sodium：列车模型面错位、异常拉伸（`StoredVertexData`）

- **根因**：yanyang.29 的 `StoredVertexCapture` 动态代理让 Blockbench 模型的 `ModelPart.render` 捕获消费者同时实现 Sodium `VertexBufferWriter`，命中 Sodium 优化实体立方体路径（`CubeMixin` → `EntityRenderer.renderCuboid`）。该路径把顶点暂存在**静态共享 scratch 数组**（`CUBE_VERTEX_XY` / `CUBE_VERTEX_ZW` / `CUBE_FACE_NORMAL`），Sodium 只假定单一渲染线程使用；而 `StoredVertexData.write` 在模型加载 worker 线程上并发执行多个 `ModelPart.render`，多线程同时写这些数组导致顶点位置、UV、法线互相覆盖，表现为列车模型面错位并被异常拉伸。该实现还硬编码了 Sodium 36 字节 `EntityVertex` 布局，跨版本不稳定。
- **修复**：删除 `src/main/java/org/mtr/model/StoredVertexCapture.java`；`StoredVertexData.write` 恢复为每次调用新建独立的私有 `StoredVertexConsumer`，只走原版逐顶点 `Cube.compile` 路径（无共享静态状态、无 Sodium 版本依赖），自动兼容所有渲染器。模型烘焙是一次性加载成本，不影响逐帧性能。

### VulkanMod（Beryl 着色管线）：轨道渲染颜色错误

- **根因**：VulkanMod + Beryl 开启时，`BakedRailRenderer` 按真实世界光烘焙 `EXTERIOR` 轨道几何（站台的方块光常为 15）。Beryl 的实体着色器把打包光照中的 block nibble 解释为附加暖色自发光（约 `2 * (block / 16)^2 * (1, 0.7, 0.5)`，block=15 时为 1.76 倍），导致轨道整体偏暖、过曝并丢失材料颜色；普通静态模型此前已用 `pack(4, 15)` 规避（`VulkanCompat#staticModelBakedLight`），而轨道烘焙与动态默认轨道未走该上限。
- **修复**：`BakedRailRenderer` 中 3D 轨道模型烘焙光照改为 `CapturedModelLight.toPackedLight(VulkanCompat.capBlockLightForBeryl(light))`（全亮阶段仍为 `FULL_BRIGHT`），默认轨道 `quads` 同样在写入前截断；`RenderRails` 的动态 `NORMAL` 轨道表面同步使用 `capBlockLightForBeryl`（`FLASHING`/`COLORED` 仍用 `overlayLightForBeryl`）。只截断 block nibble，保留真实天空光与昼夜/隧道衰减；非 Beryl 环境原样透传。

### Radiance：游戏无法启动（环境/JDK 运行时冲突，非模组代码）

- **根因**：JVM 错误报告为 `EXCEPTION_UNCAUGHT_CXX_EXCEPTION`，崩在 Radiance 原生 `core.dll` 的 JNI 导出内（`com.radiance.client.opengl_ui.OpenGLUiProxy.completeResize()`，历史报告另有 `Pipeline.getAttributes()`）。崩溃进程模块列表显示：Zulu JDK 的 `bin\msvcp140.dll`（575,056 字节，旧版，JVM 启动即加载）遮蔽了 `C:\Windows\System32\msvcp140.dll`（652,136 字节，新版 VC++ 运行时）。Radiance `core.dll` 依赖新版 MSVC v14 运行时，旧版 C++ 运行库导致 ABI 不匹配，在 `std::mutex` 等操作中抛出未捕获 C++ 异常并直接终止 JVM；这对应 Radiance 官方 README 的 “Windows fix: JDK runtime libraries”。
- **处理**：旧 DLL 在 JVM 启动时已映射，模组无法在进程内替换，需在游戏外修复：关闭游戏与启动器，将所用 JDK `bin` 目录（本次为 `C:\Program Files\Zulu\zulu-27\bin\`）下的 `msvcp140.dll`、`vcruntime140.dll`、`vcruntime140_1.dll` 重命名为 `*.bak`（同目录已有 `.bak` 时注意保持原 `.dll` 不再存在），确认已安装最新 Microsoft Visual C++ v14 x64 Redistributable（或更新 JDK）后重启，使进程加载 System32 新版运行时。另在 `VulkanCompat` 新增 `warnIfRadianceJdkRuntimeShadowed()` 并在 `MTRClient` 初始化时调用：检测到 Radiance 且 JDK 自带较旧的 `msvcp140.dll` 时输出上述修复指引，避免静默原生崩溃。

### AI 乘客：与普通玩家一致

- **客户端 `AiPassengerEntity extends RemotePlayer`**：
  - 不再覆盖 `isPickable` / `isPushable` / `shouldShowName`、不设置 `invulnerable`、不再用 `shouldRenderAtSqrDistance=false` 隐藏原版渲染；普通 0.6×1.8 玩家碰撞箱、可拾取/可推动、名牌显示、皮肤（`PassengerSkinManager`）与普通远程玩家一致。
  - 不再手工调用 `walkAnimation.update(...)` 或空 `tick()`：恢复原版 `RemotePlayer.tick`（`aiStep` 处理插值/推动/bob/swing，`calculateEntityAnimation` 按真实逐 tick 位移以 `min(distance*4, 1)` 与 `0.4` 平滑更新 `walkAnimation`）。
  - TSC 渲染器在每帧采样到的目标位姿只记录为待处理目标；每个客户端 tick 在 `tick()` 中一次性通过原版 `lerpTo(..., 2)` / `lerpHeadTo(..., 2)` 与逐 tick `deltaMovement`（带限幅）应用，首次出现与远距离/瞬移直接定位并清除残留插值状态。上一版在渲染帧里多次 `lerpTo`，每 tick 只消费一步导致位移/速度减半且 `deltaMovement` 按帧计算；同时实体被原版渲染抑制，因此实际表现与之前无差别。
- **`RenderPassengers` / `RenderVehicles`**：AI 乘客不再额外调度 MTR 自定义乘客模型绘制（避免与原版玩家渲染重复），仅同步位姿；保留实体注册失败时的旧模型回退。`PassengerCollisions` 的玩家尺寸碰撞箱继续生效。
- **服务端 `ServerAiPassengerManager`**：每个服务器 tick 对手动伪玩家调用 `ServerPlayer#doTick()`（即 `Player#tick`：方块/实体碰撞、台阶高度、重力、推动、原版 `WalkAnimationState` 更新），由相邻快照目标差计算每 tick 速度并做比例位置修正与卡死回退；地面乘客保留原版重力与落地判定，车载乘客禁用重力（等价于被载具承载）。Fabric/NeoForge `FakePlayer` 子类仍是真正的 `ServerPlayer`（`minecraft:player`），`broadcastToPlayer=false`、`shouldBeSaved=false`，不存档、不向真实客户端广播。

### 验证与限制

- 本地：修改 Java 全部通过 java-parser 语法校验，并通过 Stonecutter 1.21.1 / 1.21.4 双目标预处理后语法校验。
- 根因结论来自测试日志、`hs_err_pid22464.log` 模块加载列表、JVM 崩溃栈以及反编译的 Sodium 0.8.15 `CubeMixin` / `EntityRenderer` 字节码。
- 限制：本机未启动 Minecraft 客户端/服务端实测；Radiance 修复需用户按上述步骤处理 JDK 内置 DLL（或更换/更新 JDK）；服务端伪玩家坐标为不含客户端地面扫描的近似值，每维度最多 64 名/96 格范围，行为通过原版玩家 tick 近似而非真实网络连接。

## 4.1.0-beta-2.yanyang.29 (2026-12-27)

依据《MTR-Yanyang 1.21.x 资源包创建器无法打开 + 全量审查报告》（C1–C9、H2、R10、R20、L2/L3/L5/L6、TSC S7/S9/S11）与《AI 乘客以 minecraft:player 形式实现的方案》修复，并将 AI 乘客改为真正的 `minecraft:player` 实体。

### 资源包创建器与网站（C1–C9）

- **C1/C8：创建器页面无法打开的真实原因**：创建器固定挂载在 `/creator/`，但 `website/package.json` 仍用 `--base-href a`，且 `DataService.getUrl` 用 `document.baseURI` 解析 API。`<base href="a">` 在 `/creator/` 下把相对资源解析为 `/creator/a/...`；同时 API 实际应位于站点根 `/mtr/api/creator/*`，解析到 `/creator/mtr/api/...` 会命中创建器静态 Servlet 并返回 HTML。现构建改用 `--base-href /creator/`，`DataService.getUrl` 直接使用 `location.origin + /mtr/api/creator/`，页面资源与 API 路由均落到正确位置。
- **C2/C9：缺失资源返回 200 HTML 掩盖错误**：`ResourcePackCreatorWebServlet` 原先对任意缺失资源返回 200 HTML 回退页，且用 `String#replace` 删除路径中所有 `/creator/`。现仅 `index.html` 缺失时返回说明页；其他缺失资源（JS/CSS 等）返回标准 `404 Not Found`；前缀改为 `substring(expectedPath.length())` 只剥离一次；增加 `..` 路径穿越拦截与异常 500 处理。
- **C3：发布构建未校验 MTR 创建器网站**：`build-fabric.gradle.kts` 与 `build-neoforge.gradle.kts` 仅校验 TSC 的 `org/mtr/core/generated/WebserverResources.class`。现新增 `verifyResourcePackCreatorWebsite` 任务（检查生成的 `org/mtr/generated/WebserverResources.java` 大小与 `index.html`、`main-*`/`styles-*` 条目）并挂到 `shadowJar`；与既有 `verifyTransportSimulationCore` 一起保证两个网站都真正嵌入发布包。
- **C4：上传 zip 先重置后校验**：`ResourcePackCreatorUploadServlet` 在上一版已改为归档校验通过后才 `reset()`；本版进一步把 `ResourcePackCreatorUploadServlet` 的转换构建提前到重置之前，并将 `CustomResourcesConverter` 异常改为返回 400 且保留当前会话；无 `mtr:mtr_custom_resources.json`、条目/大小超限等均返回带 `{"error": ...}` 的 400 响应。
- **C5/C6 复核**：`.28` 已有修复（`SoundComponent` 试听使用 `replaceWrapper=false`，模型选择列表使用 `Object.create(null)`、重名追加序号并以 `hasOwnProperty` 匹配），本版复核确认无问题；未改动。
- **C7：API 错误显示**：`DataService` 现在从服务器 `{"error": "..."}` / `statusText` / HTTP 状态提取可读消息；服务端各创建器 Servlet 的 400 响应不再是空 `{}` 而是带具体原因的 JSON，错误条可显示原因且不替换当前编辑器状态；上传失败仍释放 busy 状态。
- **上传/导出错误信息**：操作的更新解析失败、试听参数缺失、导出名称/描述无效等均返回可读错误 JSON。

### 渲染/性能/工具复核（H2、R10、R20、L2、L3、L5、L6）

- **R10：Sodium 顶点写入提示（已实现）**：新增 `StoredVertexCapture`：运行时探测到 Sodium `VertexBufferWriter` 后，用 JDK 动态代理同时实现 `VertexConsumer` 与该接口（`push` / `sodium$push` 两个版本方法名均在调用处理器中兼容，解码 EntityVertex 36 字节顶点：位置/UV/打包法线）；未安装 Sodium 或接口不匹配时自动回退原 `StoredVertexConsumer`。不引入编译期 Sodium 依赖、不增加打包依赖，也无类加载风险。
- **H2：地图瓦片**：`MapTileResource` 列生成改为 1.5 ms 时间预算（至少 1 列、最多 8 列）而非固定列数；使用可变 `BlockPos` 与原始 RGB 整数计算，移除逐像素 `Color`/`BlockPos` 分配；颜色与光照结果保持一致。
- **L2：乘客在线皮肤默认关闭**：`PassengerSkinManager` 默认 `onlineSkins=false`（首次运行配置文件也写 `false`），不再默认向 Mojang/CSL 请求 102 个预置账号皮肤；需要真实正版皮肤的用户可显式改为 `true`。已有显式 `true` 的旧配置保持开启。
- **R20/L3/L5/L6 复核**：当前代码已有 R20 候选节点缓存 + 20 帧重扫、`MTRClient.findDepot` 方块位置缓存、`RailActionModule` 每 tick 合并广播、`LoopingSoundInstance` 停止/重启；均为 `.26`/`.27` 已修复项，本版复核无需改动。

### TSC（S7/S9/S11）

- **S7：轨道/乘客客户端扫描**：`Simulator` 新增 `RailSpatialIndex`（256 格均匀网格，`sync()` 时重建）；`Rail.tickUpdate()` 只做阻塞信号集合快照更新并返回 `needsUpdate`，客户端推送改为按每个客户端更新半径查询网格单元后再做精确 `closeTo` 过滤，复杂度由 O(轨道×客户端) 降为 O(轨道 + 候选)。`Home.tick` 在无客户端连接时跳过广播循环。
- **S9：立即部署忽略信号与其他列车**：`Simulator.instantDeployDepots` 不再向 `simulateVehicles` 传 `null` 位置表，而是维护与正常 tick 相同的双代车辆位置表并按秒轮转；每个 sidings 模拟都带信号/其他车辆占位，超长或异常 siding 逐项隔离。
- **S11：损坏存档启动崩溃**：除既有 `Siding.initVehiclePositions` 逐车 try/catch 外，`Simulator` 构造时对 depot 初始化、siding 车辆位置初始化、每个 home 的乘客 `writeVehicleCache` 逐项 try/catch 并记录日志，单个损坏条目不再中止启动。

### AI 乘客：真正的 `minecraft:player` 实体

- **客户端 `AiPassengerEntity extends RemotePlayer`**：每个可见/车载 AI 乘客现在是在 `ClientLevel` 实体存储中注册的真实 `AbstractClientPlayer`（`EntityType.PLAYER`，UUID=`new UUID(passengerId,0)`，名称同 TSC 乘客）；`ClientLevel.addEntity` 会自动将其加入 `ClientLevel#players()` 与客户端 ticking 列表，其他客户端模组可通过标准实体/玩家 API 发现、读取位置/朝向/皮肤。`getSkin()` 直接返回 `PassengerSkinManager.getSkin(passengerId)`；`tick()` 为空（状态由 TSC 数据驱动，不运行客户端玩家逻辑）；`isPushable/isPickable/shouldShowName` 为 false；`shouldRenderAtSqrDistance` 返回 false 避免与 MTR 现有模型渲染器重复绘制，视觉与姿态保持不变。`AiPassengerEntityManager` 提供 2048 LRU、80 帧未使用淘汰、维度切换/断开清理。
- **服务端伪玩家 `ServerAiPassengerManager`**：在服务器每 tick（每 2 tick 快照）于模拟器线程计算在线真实玩家 96 格范围内的 AI 乘客近似世界坐标（空闲漫游/步行插值/站台候车/车载头部附近确定性偏移），在服务器线程创建/更新每维度最多 64 个伪玩家并分批创建（每次快照最多 8 个）。Fabric 使用 `FabricAiPassengerPlayer extends Fabric FakePlayer`，NeoForge 使用 `NeoForgeAiPassengerPlayer extends NeoForge FakePlayer`，均为真正的 `ServerPlayer`（`minecraft:player`），通过 `ServerLevel.addFreshEntity` 同时进入服务端实体存储与 `ServerLevel#players()`，服务端模组可通过 `players()`、`getPlayers(predicate)`、`getEntities(EntityType.PLAYER)`、`instanceof Player/AiPassengerServerPlayer` 等正常识别与访问。伪玩家 `broadcastToPlayer` 恒为 false（真实客户端不会收到重复玩家实体）、tick 为空、`shouldBeSaved` 为 false（不写入存档）；60 tick 未出现在快照中即从世界移除，并通过新增 `PlayerListAccessor` mixin 清理 `PlayerList` 的 stats/advancements 缓存条目，避免长期会话内存积累。
- **语言与通信**：AI 乘客实体创建、注册、渲染与 TSC 数据交互必须操作 Minecraft JVM 对象，继续以 Java 实现并避免逐帧对象分配；项目原生管线（C++/Rust）继续使用 Panama FFM（JDK 22+，旧 JVM 回退 Java），本版未引入任何 JNI。

### 验证与限制

- 本地：`Transport-Simulation-Core` 使用 Gradle 9.8.0 离线编译成功并运行 `test`（含 `path-computation`，全部通过）；全部修改 Java 通过 java-parser 语法校验及 Stonecutter 1.21.1/1.21.4 双目标预处理校验；JSON 配置校验通过。
- CI：四目标 `Build 1.21.x` 与七平台 `Native Vulkan OBJ pipeline`；网站构建/嵌入由新增校验任务检查。
- 限制：本地无 Minecraft 客户端/服务端运行环境且未完成网站 npm 构建，客户端/服务端的实机表现（实体可见性、皮肤、车载位置、模组查询、创建器浏览器打开）未在游戏内实测；伪玩家位置为不含客户端地面扫描的近似坐标；每维度最多 64 个近玩家伪乘客（范围 96 格），远处乘客不创建伪玩家。

## 4.1.0-beta-2.yanyang.28 (2026-12-24)

基于《MTR-Yanyang 1.21.x + tsc-1.21.x 全量复审报告（手动驾驶与 20 秒卡顿）》修复。报告新增 13 项（MD1–MD6、GC1–GC7）；本版修复 MD1–MD6、GC2/GC4/GC5 并进一步降低 R20 节点扫描频率，其余条目逐一复核说明。

- **手动驾驶：登车时立即发送初始上车包（MD1/MD6，高）**：`VehicleRidingMovement.startRiding` 在设置 `ridingVehicleId` 之后才判断 `if (ridingVehicleId == 0) sendUpdate(false)`，真实车辆/电梯 ID 永不为 0，初始包从未发出。现在仅在新登车或换车厢时发送一次初始包；同步刷新 `isHoldingDriverKey` 并重置按键计数，登车时即携带正确的 `isDriver` 标志；`sendUpdate` 在本地玩家为 null 的过渡帧跳过，避免产生空 `ridingEntities` 被服务端拒绝（MD5）。
- **手动驾驶：服务端首次上车校验放宽并支持重试（MD2/MD3，高/中）**：首个驾驶包被拒的另一个来源是线程化模拟时 `simulator.run` 的 250 ms 等待：模拟器线程在路径计算/保存/GC 后短暂繁忙即超时。等待上限提高到 1000 ms，并保留基于真实车辆位置（允许整列车长度）与电梯楼层位置的校验；同时客户端在骑乘期间每秒重发一次骑乘状态（`RIDING_RESYNC_INTERVAL_MILLIS`），瞬时超时后下一包即可完成注册，不再永久丢失司机状态。仍保留防止任意位置伪造上车/切换 `noPhysics` 的校验。
- **手动驾驶：无权限时给出提示（MD4，中）**：持钥匙按加速/制动但无法驾驶时，不再静默无反应：钥匙车厂不匹配/过期提示 `gui.mtr.driver_key_invalid`，钥匙无驾驶权限提示 `gui.mtr.driver_key_cannot_drive`，车辆资源未启用人工驾驶提示 `gui.mtr.manual_driving_disabled`（3 秒节流，新增中英文翻译）。
- **20 秒卡顿 / Full GC：资源文本缓存改为有界 LRU（GC2，高）**：`CustomResourceLoader.RESOURCE_CACHE` 原为 `ConcurrentHashMap`，重载期间把全部 OBJ/MTL/JSON 文本以 `String` 常驻老年代（586 辆车场景可达数百 MB），显著放大 JCM 原生分配触发的 Full GC 停顿。现改为同步 `LinkedHashMap` 访问序 LRU：总字符数上限 8M（约 16 MB UTF-16）或 2048 条目；单文件超过上限时直接返回不缓存；重载时清空并重置计数；淘汰后按需重新读取，不改变解析结果。日志中的 `jvm_gc_ms_delta=18422` 的直接触发源仍是第三方 JCM 原生脚本 `wr2a03`（171 MiB 上传/单次 177 MiB 分配），建议按报告先禁用 JCM 隔离；MTR 侧通过限制自身老年代占用降低被放大的停顿。
- **数据轮询与分包缓冲边界（GC4/GC5，中）**：移动/加载区块触发的 `PacketRequestData` 全量 ID 轮询间隔由 500 ms 调整为 2000 ms，减少大网络下持续的 JSON/分包缓冲分配（数据变更仍由服务端广播包即时推送）；分包重组上限适度收紧：每 scope 待重组包 32→8、全局待重组包 256→128、每 scope 缓冲 256→192 MiB、全局缓冲 768→512 MiB；单逻辑包分片上限仍保持 8192（约 256 MiB），大网络数据不被截断。
- **其他核对与保留项**：
  - **GC1/GC3**：JCM `wr2a03` 的原生分配/上传是本次 18.4 秒 GC 的直接触发点（第三方 mod，非 MTR 代码）；模型顶点流与 emitter 回调仍被光照变体/Radiance 捕获路径复用（`NewOptimizedModel#capturedVertices`），本版未强行释放，避免破坏纯 GL 光照变体与捕获重放；资源文本缓存的限制（GC2）是 MTR 侧主要可削减的老年代来源。
  - **H2**：复核 `MapTileResource` 已在 yanyang.26 起改为增量生成（每次 `getTile` 最多推进 4 列，`CachedFileResource#isGenerationPending` 续跑），不再一次同步执行 256×257 次世界查询；本版未再改动。
  - **R20**：手持轨道工具的异常节点候选扫描已在 yanyang.27 改为「候选位置缓存 + 每 10 帧重扫 + MutableBlockPos」，本版进一步放宽到每 20 帧重扫，不再每帧 33³ 次查询/分配。
  - **R10**：`StoredVertexData$StoredVertexConsumer` 未实现 Sodium `VertexBufferWriter` 仍已知保留（仅 Blockbench 静态烘焙一次性路径，实现需在四个构建目标引入 Sodium 编译依赖）。
  - **L2/L3/L5/L6**：`findDepot` 已有方块位置缓存、`RailActionModule` 已按 tick 合并广播、`LoopingSoundInstance` 已支持 `stopped` 与重启；`PassengerSkinManager` 在线皮肤默认值保持原行为（可通过配置 `onlineSkins` 关闭，`MAX_ONLINE_NAMES=64`），本版未改动默认隐私/网络策略。
  - **TSC S7/S9/S11**：S11 已在 `Siding#initVehiclePositions` 逐车 try/catch 隔离（`Simulator` 仅调用该方法）；S7（实体×全客户端扫描）与 S9（立即部署整日快进）属于既有架构调整项，仍按 yanyang.27 说明保留。

本地完成修改文件的 Java 语法（java-parser）与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验；手动驾驶与 GC 的运行时表现未在游戏内实测，由 CI 四目标构建、七平台原生构建与发布校验确认编译与打包。

## 4.1.0-beta-2.yanyang.27 (2026-12-23)

基于 GLM《MTR-Yanyang 1.21.x 渲染代码复审报告》（R1–R26，含 `latest (7).log` 分析）的修复版本。报告共 26 项（高 4、中 8、低 14），本版修复 23 项（R4 同时修正了文字垂直居中），复核确认 1 项非缺陷（R25），2 项（R10、R13）保留为已知项。
- **2026-12-23 修订（替换 yanyang.27 发布文件，`station_name_entrance` 专项审查 E1–E7）**：复核六种 `STYLE` 的语义——`0/1` 蓝底白字、`2/3` 无底黑字、`4/5` 无底白字，偶数短牌（logo 半高）、奇数高牌（logo 满高）；因此 **E1/E5**（`STYLE 2–5` 无牌面模型、仅保留选择轮廓）是「无底」设计而非缺失模型，**E3**（未注册 `COLOR`、不走车站颜色染色）也是设计（入口牌文字白/黑由 `STYLE` 决定），均保持原状并补充注释；**E4** 的「黑字在深蓝牌面」前提不成立（`2/3` 没有深蓝牌面），且上一版 R26 把入口牌黑字改为白字会破坏「无底黑字」样式，本修订恢复 `generateStationNameEntrance` 按请求 `textColor` 原样绘制；`StationNameEntranceBlockEntity#getColor` 明确返回 `ARGB_WHITE`（不再读取不存在的 `COLOR`），并覆盖入口牌物品提示避免「颜色随车站」的误导。修复 **E2/E7**：单格高入口牌（`aspectRatio = 1`）原先把整块方形纹理都画成 logo，`width - size - padding <= 0` 导致站名栅格为空；现在不足两倍 logo 宽时把 logo 缩为一半宽高并垂直居中，站名获得另一半宽度（`maxTextWidth` 恒为正，常规宽/高牌布局不变）。修复 **E6**：`RenderStationNameTiled` 的长度缓存增加 O(1) 边界校验（已计长度的末格仍是同类方块、下一格仍不是），相邻增删入口牌后立即失效，无需等待 1 秒 TTL。
- **2026-12-23 补充修复（手持司机钥匙可上车但无法手动驾驶）**：`PacketUpdateVehicleRidingEntities#isValidServerRequest` 在 yanyang.26 加入的首次上车距离校验直接拿 `ridingEntities` 里的 `x/y/z` 与玩家世界坐标比较，但该坐标是**相对车厢内部坐标**（通常只有几格），对正常玩家几乎永远不满足 8 格距离，导致首个上车/驾驶包被拒：`MTR.RIDING_PLAYERS` 从未登记、模拟器收不到 `manualAccelerate/manualBrake`，而客户端本地骑乘状态仍成立，于是表现为「可以上车但无法手动驾驶」。现改为在服务端按请求中的 `sidingId`/`vehicleId` 在模拟器里查真实车辆（或电梯），将玩家世界坐标与车辆车头位置比较并允许整列车长度范围（电梯按楼层位置）；未使用线程化模拟时在服务端线程直接读取，线程化时投递到模拟器线程并短暂等待，既恢复手动驾驶又保留防止任意位置伪造上车/切换 `noPhysics` 的校验。`VehicleRidingRequestValidator` 新增 `getVehicleReference` 校验 `sidingId/vehicleId` 为整数，移除错误的世界坐标比较。

- **手持轨道工具时 3D 轨道 / eye candy 变黑（R1，高）**：`RenderRails` 的 3D 轨道样式与 `RenderEyeCandy` 把 `getMaxLocalRawBrightness` 的原始 0–15 亮度直接传给 `MainRenderer.renderModel`，而模型管线将右侧 int 按 `LightTexture.pack(block, sky)` 解释：原始值低 8 位为 0，即 block=0、sky=0，所有动态路径的轨道模型与 eye candy 渲染为纯黑剪影（与烘焙轨道切换时表现为闪烁/变黑）。现两处均改为 `LightTexture.pack(getBrightness(BLOCK, pos), getBrightness(SKY, pos))`，与烘焙路径和 `PositionAndRotation` 一致。
- **刷子彩色 / 预览覆盖层忽略材料颜色、自定义速度变黑（R2，高）**：`RenderRails` 在 `COLORED`/`FLASHING` 状态只用 `RailType.getRailColor`（按速度档位匹配枚举，匹配不到返回 `ARGB_BLACK`），且从未使用 `RailResource#getColor()`。现新增 `getPreviewColor(rail)`：优先取轨道自定义样式的 `RailResource#getColor()` 作为材料颜色（补上 alpha），无自定义样式时退回速度档位颜色，未知自定义速度返回 `ARGB_LIGHT_GRAY` 而不再是不透明黑色；单向箭头与闪烁预览同样使用该颜色。
- **高站名牌文字被 `clearColor` 擦除 / 与牌面同色不可见（R3、R12，高/中）**：`RouteMapGenerator.generateTallStationName` 用车站颜色填充文字背景后，仅在不等于背景时保留文字像素并清除背景；当文字颜色与车站颜色相同或过近（黑站黑字、白站白字、浅灰站白字）时文字被一并清除或几乎不可见。现新增 `ensureContrastingTextColor`：按感知亮度差（阈值 0.25）决定是否保留请求的文字颜色，否则自动改用与背景对比的黑/白；同时统一 `ARGB_BLACK | textColor`，文字不再与背景完全同色。入口牌（`generateStationNameEntrance`）的深蓝底白字 / 无底黑字 / 无底白字由 `STYLE` 决定，最终处理见上方 2026-12-23 修订条目（恢复按 `STYLE` 请求颜色绘制，不套用车站色对比改写）。
- **出站口标识 / 子编号排版（R4，高）**：复核确认调用方传入的 `x` 是贴片内区中心，原 `textX` 在内容宽度不超过牌宽时等价于居中（改写为显式 `x - (width1 + width2) * scale / 2`，两种 scale 分支均正确）；同时发现原 `renderText` 的 `textY = y + height / 2` 把**已经居中的 y** 又向下加了半格，文字实际以贴片下缘为中心，现改为 `textY = y`，标识与子编号在贴片内水平、垂直同时居中。
- **资源重载阻塞渲染线程最长 10 秒（R5，中；日志已复现）**：`CustomResourceLoader.reload` 的 `ModelLoaderBase.awaitParsing(10_000)` 用 `Thread.sleep(5)` 在渲染线程轮询，日志出现 `Timed out waiting for async model parsing` 后继续同步预加载。现移除阻塞等待，预加载改为 `CustomResourceLoader.tickPreload()` 在每帧渲染线程以约 2 ms 预算、每帧最多 4 辆车推进（`MainRenderer.render` 以 `runGuarded("preload")` 调用）；后台解析尚未完成时当帧跳过、下一帧重试（最多等待 1200 帧），解析全部结束后仍无法构建的车辆放弃，不再每帧重试；完成时输出预加载总数与耗时。
- **烘焙轨道每帧全量扫描与单批次异常清空整帧（R6、R7，中）**：
  - 新增 `DIRTY_BATCHES`（仅重建被显式标记脏的批次）、`VISIBLE_BATCHES`（仅绘制本帧有可见轨道的批次，`render` 时 0→1 加入并在绘制后清零）、`LIGHT_DIRTY_BAKED`（区块加载标记的待重烘焙轨道）；过期轨道/`UNBAKEABLE`/空批次清理改为每 60 帧一次，光照过期扫描每 20 帧一次（实际重走仍受 0.5 ms / 256 条预算限制），稳态不再每帧遍历 `BAKED` 与全部 `BATCHES`。
  - `rebuild` 逐批次 `try/catch Throwable`：单个批次重建失败时保留上一份 VBO、清除该批次脏标记并告警一次，不再向外抛出导致本帧其余批次全部不绘制。
- **车内 AI 乘客下沉（R8，中）**：`RenderVehicles` 生成 AI 乘客站位时脚部 Y 用 `floor.minY + random * ySize`，厚地板（如 1 格高）会把乘客埋进地板；现改为 `floor.maxY`（地板顶面），与骑乘玩家使用的 `floorOrDoorway.maxY` 一致。
- **单车异常中断全部车辆渲染（R9，中）**：`RenderVehicles.render` 的逐车循环增加整段 `try/catch Throwable`，异常仅跳过该车并限频记录 `WARN`（每车仅首次），其余车辆与随后的 `VehicleCollisions.endFrame()` / `applyKnockback` 继续执行，不再留下过期碰撞盒。
- **小型站台 / 车站指示牌多行行距（R11，中）**：`SpecialSignPlatformStationRendererBase` 的 `y1` 每行固定加 `largeTextureSize`，而 `small` 模式下贴片高度是 `smallTextureSize`；现按 `textureSize + SMALL_SIGN_PADDING * signSize / dataCount` 步进（`small` 且多行时），各贴片与叠字均匀铺满整块指示牌。
- **电梯门扫描缓存永不命中（R14，低）**：`RenderVehicleHelper.DoorScanKey` 以每帧新建的 `AABB` 作为 record 字段；`AABB` 重写 `equals` 但未重写 `hashCode`，导致缓存哈希始终不匹配，电梯每帧重跑约 45 格扫描。现键改为 6 个包围盒边界原始 `double` + 位姿，值相等时稳定命中。
- **动态贴图字体加载并入门生成工作线程（R15，低）**：`loadFonts` 原先在单一 `WorkerThread` 循环中同步读取并解析 4 个 TrueType 字体，期间遮挡剔除与贴图生成全部停顿。现 `reload()` 触发独立守护线程 `MTR-FontPreload` 异步加载字体并发布 `preloadedFonts`；生成任务只检查结果，未就绪时释放该键并下一帧重试，字体加载失败保留 5 秒退避；`reload`/`close` 用代际号使旧加载结果失效。
- **动态贴图 60 秒逐出后回看显示占位（R17，低）**：`COOLDOWN_TIME` 由 60 秒延长到 180 秒，减少站名牌/PIDS 短暂离开视野后回看时的占位帧。
- **骑乘插值状态过度剪枝（R18，低）**：`PacketUpdateDynamicData` 每次动态更新用 `HIDDEN_PLAYERS` 删除大部分插值状态，而 AI 乘客不属于车辆骑乘实体，状态每包重新分配。现改由 `RenderVehicles` 每秒按最近 30 秒使用时间清理一次（`RidingPlayerInterpolation#lastUsedMillis`），不再随数据包抖动。
- **大型网络轨道几何缓存过小（R19，低）**：`RailGeometryCache` 上限由 1024 条 / 200 万 double 提高到 4096 条 / 400 万 double（约 32 MB），手持轨道工具时大型网络不再几乎全部未命中而每帧重跑 `RailMath.render`。
- **手持工具时每帧 33³ 次方块查询（R20，低）**：`RenderRails` 对玩家周围 16 格内「已连接但未登记」节点的标记扫描改为缓存候选位置：玩家方块位置变化或每 10 帧重扫一次（使用 `MutableBlockPos` 避免每次分配），每帧仅对候选列表重新读取方块并绘制，约 35,937 次/帧的查询与分配降至偶尔一次。
- **出口名拆分错误（R21，低）**：`DataHelper.splitStationExitName` 原先在字符类别第一次变化处切分，`Exit 1` 会拆成 `E` + `xit 1`。现以开头连续字母（任意大小写）或连续数字作为标识，其余去掉前导空白作为子编号，`A1`、`AB1`、`Exit 1`、`甲1` 等均正确拆分。
- **长列车跨半视距贯通道缺口（R22，低）**：`RenderVehicles` 的贯通道/护栏绘制条件由 `isWithinHalfRenderDistance` 改为 `isWithinRenderDistance`，车厢在 1/2–1 倍视距区间时与相邻车厢的连接面不再缺失（模型细节 LOD 仍用半视距）。
- **步行乘客跨视距中途消失（R23，低）**：`RenderPassengers` 的步行段两端区域都在视距外时，新增两区域中心连线到相机的最近点距离判断，仅当线段完全在视距外才剔除，长换乘通道经过视野时乘客不再中途消失。
- **步行乘客 / 骑乘者过早按半视距消失（R24，低）**：`RenderPassengers` 与 `RenderVehicles` 的最终绘制距离由 `viewDistance * 8` 改为 `viewDistance * 16`，与地形渲染距离一致。
- **大型列车碰撞注册表溢出（R16，低）**：`VehicleCollisions` 的同时注册车厢上限由 256 提高到 1024，超出 256 节的繁忙车场不再出现无碰撞/无撞击/无法接触上车。
- **复核确认非缺陷（R4 水平公式、R25）**：R4 的 `textX` 在 `x` 为贴片中心时数学上已居中（详见上条，本版仅将公式显式化并修正垂直方向）；R25 的 `CarBoxTransform` 旋转矩阵按 `Vector.rotateZ → rotateX → rotateY` 逐项推导后与 `xx/xy/xz/yx/yy/yz/zx/zy/zz` 系数完全一致，且 `extent = |R|·half` 正确，未作改动。
- **保留的已知项（R10）**：`StoredVertexData$StoredVertexConsumer` 未实现 Sodium 的 `VertexBufferWriter` 优化写路径，Sodium 仍会记录一次提示。该路径只用于 Blockbench 模型加载时的一次性静态烘焙（不是每帧绘制），且实现接口需要在 4 个构建目标中引入对应版本的 Sodium 编译依赖；本版未增加该依赖，保留为已知性能提示，不影响正确性。
- **保留的已知项（R13）**：`RenderStationNameTiled` 的相邻方块长度缓存 TTL 为 1 秒，编辑站名牌后的极短窗口内可能沿用旧长度，下个缓存周期自动修正；移除缓存会让每个平铺站名牌每帧扫描两侧方块，权衡后保留。

本地完成修改文件的 Java 语法（java-parser）与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验。报告为静态代码审查，本版所有运行时表现（黑轨、站名牌、出口牌、加载卡顿、帧时间改善）未在游戏内实测，由 CI 四目标构建、七平台原生构建与发布验证流程确认编译与打包。

## 4.1.0-beta-2.yanyang.26 (2026-12-21)

基于 GLM 5.4 审查报告（主模组 27 项、TSC / 网站补充 22 项）的修复版本，TSC `tsc-1.21.x` 分支同步修复（提交 `1eb57b70`）。

- **生命周期与内存滞留**（H1/M1/L1/L8）：服务端停止时清空 `MTR.main`、`sendWorldTimeUpdate`、`RAIL_ACTION_MODULES`、`WORLD_ID_LIST` 与 `Main.CLIENT_NAME_RESOLVER`；客户端断开时重置 `MinecraftClientData`、清空 `MainRenderer` 的全部待绘制队列（模型、半透明、按图层/文本队列并归还列表池）、重置 `DynamicTextureCache` 实例、清空 `PacketFetchArrivals` 回调；到站回调按 60 秒过期并在断开时整体清除；`SET_TIME` 看门狗由「一次 25 秒无响应即 `halt`」改为连续 3 次（75 秒）才停服，中间仅告警并重试，避免长存档/GC 卡顿误杀服务器。
- **地图瓦片在主线程同步生成**（H2）：`MapTileResource` 改为增量生成，每次 `getTile` 最多推进 4 列（每列 256 个采样点），约 1 秒可见帧内完成整块 256×256 瓦片，单帧不再执行约 6.6 万次世界查询；`CachedFileResource` 增加 `isGenerationPending` / `getRegenerateDelayMillis` 支持多步生成；移除了区块加载回调里同步请求整块瓦片的调用，地图界面请求时才生成。
- **每次 `PacketUpdateData` 刷新全部动态贴图**（H3/M9）：仅当数据包含 `stations` / `platforms` / `routes` / `simplifiedRoutes` / `sidings` 非空数组时才刷新动态贴图，车厂生成状态推送（仅 `depots`）不再作废并重排全部贴图；其余刷新以 250 ms 窗口合并；未使用贴图逐出时间由 10 秒延长到 60 秒，回看站名牌不再先显示空白。
- **资源包创建器预览 ID 覆盖已安装车辆**（H4）：`registerVehicle` 重复注册同 ID 预览时先移除旧预览（并释放其模型）；`clearCustomVehicles` 删除预览后从 `VEHICLES` 中找回同 ID 的资源包车辆并写回 `VEHICLES_CACHE`，清空预览不会再把原车从查找表里删掉直到下次重载。
- **分包硬上限与全局配额**（H5/M6）：`MAX_CHUNKS` 由 2048 提高到 8192（单逻辑包约 256 MiB）；接收端按连接/玩家 scope 隔离配额（每 scope 最多 32 个待重组包、256 MiB），全局上限 256 包 / 768 MiB，单个客户端无法再占满全服槽位使其他玩家数据包被丢弃。
- **轨道烘焙脏批次全量扫描**（H6）：新增 `CELL_RAILS` 单元格→轨道索引，脏批次重建与区块加载引起的光照失效只遍历受影响 512 格区域内的轨道，不再每个脏批次/每个区块加载都扫描全部 `BAKED`；移除/替换/失效时同步维护索引。
- **原生管线 JNI 清理与重连泄漏**（S1/H7/L7/M10）：删除 `NativeRuntime` 的 `submitFrameNative` / `shutdownNative` native 声明、`wrmain.cpp` 的 JNI 导出与 `wrctor_tests` 的 JNI 断言（测试改为断言不存在 JNI 导出）；Java 与原生边界统一只走 Panama FFM 控制调用 + 共享内存负载（JDK 22+），JDK 21 及以下直接保持 Java 渲染器并记录一次日志，不再存在 JNI 绑定缓存指向旧库的问题；原生库每进程只解压并 `System.load` 一次，重连复用同一副本并显式 `wr_boot` / `wr_shutdown`，teardown 只删除 region 文件；原生构建请求等待由 60 秒缩短到 15 秒，首次超时即 `disable()` 熔断整个原生管线；同步更新 `docs/NATIVE_VULKAN.md`、`native/README.md`、`wrx.hpp`、`wrobj.hpp`、`NativeCommMethod` 与 CMake 注释。
- **骑行包与编辑包服务端校验**（M7/M8）：`PacketUpdateVehicleRidingEntities` 仅在玩家已处于骑行状态时接受持续更新；首次上车要求与声明的车辆坐标距离 ≤ 8 格，未骑行时拒绝下车包（保留单人/客户端正常上车流程）；`PacketUpdateData` / `PacketDeleteData` / `PacketBlockRails` / `PacketTurnOnBlockEntity` 增加服务端编辑权限校验：单人/局域网主机保持原有开放编辑，专用服务器仅创造模式或 OP（权限等级 ≥ 2）可执行；模组自身服务端转发的 `serverPlayer == null` 请求不受影响。
- **渲染剔除与客户端性能/修复**（M2/M3/M4/M5/M11/M12/L3–L7）：`CullingHelper` 用 yaw + pitch 计算 3D 前向向量做点积，俯视/仰视时正下方车辆与乘客不再被误判在相机后方；`RenderLifts` 在遮挡查询和门/文字/模型处理前先按真实视距做 AABB 预剔除；`RenderPassengers` 在做 `getIdlePosition` 地面扫描前先按区域/站台轨道包围盒预剔除；OBJ 文本读取移入工作线程（`ObjModelLoader` 新增 `Supplier<String>` 重载），资源重载解析等待由 60 秒降到 10 秒；`PassengerSkinManager.reload` 清空 `registeredSkins`，修复 F3+T 后乘客皮肤绑定到已释放纹理的问题；`DrivingGuiRenderer` 对 `Screen#getTitle()` 可空做保护；`findDepot` 增加方块位置缓存并在数据更新/断开时清空；平铺站名牌左右长度扫描增加 1 秒缓存；`RailActionModule` 每 tick 合并广播一次；`LoopingSoundInstance` 支持停止并在重新靠近时重启。
- **TSC 核心模拟与保存（`tsc-1.21.x` `1eb57b70`）**（S2–S8/S10–S12）：方向查询遇到无站台车站不再除以零（跳过该车站回退其他解析），CSA 在解析前快照并清空请求队列、失败不会留下半填充 `requests`，方向请求队列上限 128（满则拒绝，乘客回退重试冷却而不是永久 `Long.MAX_VALUE`）；车厂内停靠车辆不参与路线拥堵标记；截断/损坏 MessagePack 改为抛异常并在 `FileLoader` 删除文件，序列化异常向上抛出使原子写入放弃提交；车厂频率上限 3600 且每小时发车循环封顶；等车乘客只扫描当前路线所属车厂的侧线（按侧线 ID 去重），避免 O(乘客×全侧线×发车)；路径生成改为每个模拟器 tick 共享 5 ms 预算（`SidingPathFinder` 线程级 deadline）而非每侧线每方向各 5 ms；损坏车辆文件在 `Siding.initVehiclePositions` 逐车隔离、`Vehicle#initVehiclePositions` 与 `VehicleExtraData#setRoutePlatformInfo` 对越界/空路径防护；`Angle.normalizeAngle` 非有限值与无限循环、`Utilities.clampSafe` NaN、`RailMath#getMaxVerticalRadius` 零高度除零、`PathData#getRail` 回退轨道缓存、`Siding` 失败日志去重集合加锁。
- **TSC HTTP 层加固**（S13–S17）：异步请求超时由 0 改为 30 秒（`ServletBase` / `WebServlet`）；模拟器 `queuedRuns` 上限 512，队列满返回 503 `Service Unavailable`；请求体上限 4 MB→1 MB 并增加 4 并发解析信号量，避免并发大 JSON 撑爆宿主 JVM；顶层非对象 JSON 映射为 400 而非 500；`sendResponse` 异常路径补 `asyncContext.complete()`；OBA 到站查询窗口单边由 24 小时收窄到 6 小时，`ArrivalsRequest` 单站台上限 100、总量上限 2000，OBA 到站明细最多 1000 条、引用 trip 最多 2000 条；新增 `HttpResponseStatus.TOO_MANY_REQUESTS` / `SERVICE_UNAVAILABLE`。
- **资源包创建器与 `website/`**（S18–S22）：`ResourcePackCreatorUploadServlet` 的 `/zip` 先完整解析验证 zip 再 `reset()`，非法 zip 不再先清空整个会话（含备份文件）；`play-sound` 响应不再替换 `DataService.resourceWrapperDTO`，试听不再静默丢弃对话框内未保存编辑；`DataService` 请求带序号，乱序到达的旧响应不会覆盖新快照；错误保留当前编辑界面并显示服务器/网络错误信息（带关闭按钮），仅首次加载失败显示全页错误；上传失败时清除本地 busy 状态；`DataService` URL 改为基于 `document.baseURI` 解析 `mtr/api/creator/...`，不再固定裁掉路径 8 个字符；`update` id 与 `play-sound` soundId/value 做 URL 编码；模型选择器使用 `Object.create(null)` 字典、重名显示名追加序号、`matchData` 用 `hasOwnProperty` 防原型键（`constructor` / `__proto__`）导致选错模型或崩溃；折叠面板 `move` / `duplicate` / `delete` 校验 `editingIndex`；模型标题优先显示 `minecraftModelPropertiesResource`。
- **未完全重构的遗留项**：S7（每 tick 实体×全客户端扫描）与 S9（立即部署的整日快进）属于更大的架构调整，本版未改动；S17 的 CORS `*` 与监听所有网卡保持原行为（仅本地/局域网使用假设）。

本地完成全部修改文件的 Java 语法与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验；TSC 本地 Gradle `compileJava` 与 120 个单元测试全部通过。运行时表现（原生管线重连、权限行为、HTTP 限流、资源包创建器）未在游戏/浏览器内实测，由 CI 四目标构建与原生七平台构建验证编译与打包。

## 4.1.0-beta-2.yanyang.25 (2026-12-20)

- **站名牌 / 指示牌 / PIDS / 路线图多行动态文字排版修复**：`DynamicTextureCache#getTextPixels` 在 yanyang.24 改为「逐行等比缩放」后，每行基线仍用未缩放的 `textOffset` 再乘当前行的 `scale`，不同宽度的行（例如短中文 + 长英文站名）会挤到同一高度：行距按该行比例收缩后与上一行重叠、整块文字偏向顶部。现在先对每行求出实际缩放比例并累计**缩放后的行高**，把整块文字在可用高度内垂直居中，再按行绘制；未触发宽度收缩时与原布局逐像素一致。
- **点阵显示屏（滚动文字）修复**：`RouteMapGenerator#downsample` 把 2×2 样本值直接累加进 `byte`，四个全亮样本合计 256 溢出回绕为 0，实心笔画内部反而出现空洞；现改为 `int` 累加、四舍五入并夹取到 255，边缘不完整块按实际样本数平均。`generatePixelatedText` 在 `fullPixel=true` 且调用方传 `Integer.MAX_VALUE` 时 `newMaxWidth * 2` 溢出为负，整块显示屏空白；现饱和到 `Integer.MAX_VALUE`。字体尚未就绪时不再构造 0 尺寸的 `NativeImage`。
- **指示牌出站口标识字母修复**：`SignResource#getStationExits` 的子出口条目现在也创建归一化后的副本（而不是把车站实时 `StationExit` 原对象塞进 1 秒缓存），带首尾空白 / 全角字符的出口名不会再被 `DataHelper.getSplitStationExitName` 拆成空白或过宽的标识。同一指示牌位放多个出口（或辅助文字挤占宽度）时 `SpecialSignRouteStationExitRendererBase` 会按 `scale` 压缩出口贴片宽度，但传给 `renderText` 的内边距没有同比例缩放：`width - 2 * padding` 变为负数，`renderText` 算出负的横向缩放，字母互相重叠或跑出贴片。现在内边距随出口贴片一起按 `scale` 缩放，并在 `SpecialSignStationExitRenderer` 中拦截无可用宽度的绘制，标识字母与子编号按字体宽度正常排布。
- **动态贴图字体加载节流**：四个捆绑字体全部读取失败时，`DynamicTextureCache#loadFonts` 接下来 5 秒内不再为每个请求重试全部字体文件，避免缺字 / 损坏资源下每帧刷日志并占满生成线程；资源重载后立即允许重试。
- **纯 GL 光照变体构建与切换开销**：`NewOptimizedModel` 的光照变体每帧新增 1 ms 时间预算（原仅限制 16 个），避免同一帧内连续重放并上传多个大模型造成尖峰；同一 `(模型, 阶段)` 组内切换基础 / 变体 VBO 改用 `bindVariant` 只绑定 VAO，不再每次重新 `setDefaultUniforms` / `apply`。
- **其他审查修复**：`VehicleWeatherCover` 跳过尚未解析出转向架位置的车厢（此前 `PositionAndRotation` 退化为原点，会在世界原点生成虚假遮雨罩），并隔离单个异常载具；`RenderVehicles` 把司机钥匙检测从每节车厢每帧提前到每列车每帧，避免对全部车厢重复读取手持物品；`BakedRailRenderer#invalidate` 清空上一帧 `READY_BATCHES` 引用。

## 4.1.0-beta-2.yanyang.24 (2026-12-19)

- **列车、电梯与 3D 轨道模型在夜晚 / 隧道中不再高亮（真实方块光照）**：原版 4.1 的模型绘制把「方块光与天空光的较大者」这一个 0–15 标量作为颜色乘数，叠在顶点里烘焙的「全亮」光照贴图坐标上——天空光在夜晚会随时间变暗，但标量不知道光来自哪一路，露天下列车采样到天空光 15 就按全亮绘制，午夜的车体仍是白天亮度；光影包则直接把顶点里烘焙的方块光 15 当成满级火把光。现在：
  - `PositionAndRotation#light`（列车、转向架、电梯）与 3D 轨道模型改为真正的 `LightTexture.pack(blockLight, skyLight)`，所有渲染路径（纯 OpenGL、VulkanMod / Beryl 合批重放、Radiance 捕获重放、电梯 `ModelPart` 四边形）都拿到真实的方块 / 天空光分量，光照贴图按时间变暗，光影包按真实光计算。
  - 纯 OpenGL 的静态顶点缓冲不能逐实例改变光照，`EXTERIOR` 阶段的每个实例改用「按打包光照缓存」的静态缓冲变体（`NewOptimizedModel#lightVariant`）：每个不同的光照值把保留的顶点流重放一次并缓存，之后每帧只是一次 VBO 绑定；每模型最多 4 个变体、全局 64 MiB 预算、每帧最多 16 次构建，超出的实例当帧退回全亮缓冲 + 颜色变暗。自发光阶段（灯、内部、显示屏）不变。
  - 原生 Vulkan 管线没有光照贴图，实例亮度改用原版 `Level#getMaxLocalRawBrightness` 的标量缩减 `max(block, sky − skyDarken)`：夜晚与隧道里随之变暗；烘焙轨道批次按实例位置采样。
  - Beryl 下合批重放沿用乘客的方块光上限（`VulkanCompat#capBlockLightForBeryl`），站台满级方块光下不再是信标。
  - 修复骑乘玩家在相对（相机）渲染坐标下采样到错误位置的光照（改为车厢自身光照）。
- **站名牌 / PIDS / 路线图乱码与中文缺失**：
  - 动态贴图的字形来源只有 Noto Sans + Noto Serif **TC**，而 TC 字体不含 们/这/说/场/换/轨 等简体字，这些字落到系统回退——`SystemFontFallback` 跳不过 `Dialog` 逻辑字体（`canDisplay` 对所有字符为真），于是简体字用平台复合字体（Windows/macOS 上与 Noto 混排、Linux 上是方块 / 乱码）。现在按码点在捆绑字体列表里找：Noto Sans → Noto Serif SC → Noto Serif TC → Noto Sans TC（繁体中文客户端把 TC 放前）；系统字体回退跳过逻辑字体；捆绑字体读取失败不再闩锁到 `Dialog`，等待下次重试。
  - 文字过宽时不再横向压扁（6 字站名被压到 0.62 倍宽、27 字英文压到 0.5 倍，CJK 方块字最先糊成一团）：改为等比缩放，每行按水平对齐居中 / 靠右；空行的 0/0 NaN 变换修复。
  - 列车滚动显示屏的点阵文字以 24 px 光栅、每点一个像素、50% 阈值采样，细于半个点的笔画（線/體/鹽，甚至「火车东站」）整体消失而拉丁字母仍然可读。现在以 2× 分辨率光栅化并按 2×2 覆盖率平均、25% 阈值点亮点。
- **指示牌出站口标识重叠与中文缺失**：
  - 出口名现在 trim + NFKC 归一化：输入成「A 」的出口原先以空白子部分被当作子出口再次列出，牌上出现两块「A」；「 A」产生空白标识；全角「Ａ」与「A」成了两个出口。同名子出口只列一次（导入 / 旧数据）；`StationScreen` 的输入同样归一化。
  - 聚合出口（标识「A」）的目的地先把车站自身名为「A」的出口排在前面：此前取遍历顺序的第一个目的地，排在前面、只有英文的「A1」让「A」牌只显示英文、双语主出口的中文从未显示。渲染时优先取带「|」的多语言目的地。
  - 标识与子编号的宽度改用指示牌自己的字体测量（原按原版字体测量、按 Noto 绘制，宽字形会挤到子编号）。
  - `serializeExit` 对 ≤8 个 Latin-1 字符 / ≤4 个任意字符的名字保持历史编码（旧 NBT 选择仍有效），更长的名字改为 FNV-1a 哈希（此前超过 8 字符的名字头部被丢弃、字节互相覆盖，「North Exit 1」与「South Exit 1」是同一个 id，选中一个即两个同时画出）。
  - `getStationExits` 按 1 s 缓存；新增 `SignResource#clearCaches`，断开连接 / 切换维度时清空站名牌缓存（此前同坐标的牌子会继续渲染上一个世界的车站 / 站台数据）。
- **全仓审查修复**：
  - NeoForge 1.21.4：方块贴图集自 1.21.2 起改名 `block_textures.png`，`ModEventBusClient` 仍匹配 `blocks.png`，`CustomResourceLoader.reload()` 从未触发——1.21.4 NeoForge 下不加载任何载具 / 标牌 / 轨道。改为同时匹配新旧贴图集路径名（两版本持有该路径的常量不同：1.21.1 的 `InventoryMenu.BLOCK_ATLAS`、1.21.2+ 的 `TextureAtlas.LOCATION_BLOCKS`，而该文件整体处于 Stonecutter 注释作用域内无法再放版本指令）。
  - 碰撞箱：车体包围盒原先按地板 / 门位的 `addBox` 映射重算，而该映射与网格顶点的实际摆放并不一致（离中心摆放的部件会镜像到车体另一端）。现从车辆实际绘制的网格分组读取顶点包围盒（`NewOptimizedModelGroup#vertexBounds`），壳体与屏幕上的车体一致；仍按车辆声明包络夹取。
  - 红石驱动的双面信号机只封锁正面轨道：`checkForRedstoneUpdate` 在循环内被第一面启动冷却，第二面的 id 永远被拒；移到循环之后。
  - Beryl 切换后 OBJ 模型消失：原生解析的 OBJ 没有 GL 顶点缓冲，切换后的重载再次把它们原生重建；Beryl 激活时改走（双路径的）javagl 解析。
  - Beryl 过渡窗口把骑乘玩家踢下列车：窗口期间没有 `movePlayer`，骑乘冷却 5 帧后判定「没有在骑乘」。`VehicleRidingMovement#setRenderPaused` 暂停冷却。
  - 翻车 / 碰撞判定不再依赖载具遍历顺序（`ridingAnyVehicle` 之前由「被骑的载具是否已遍历到」决定）。
  - `NewOptimizedModel`：专用上传 `Tesselator`（发射器在顶点中途抛出时 1.21.1 的 `BufferBuilder#build` 会先抛出而不复位，原版共享 Tesselator 从此带着半个顶点；现在失败时换新）；`appendCapturedAsQuads` 复位 `translationOnly`（之前一次平移重放后下一次 OBJ 合批会带着区域锚点偏移）；`releaseAll()` 连同光照变体一起关闭缓冲。
  - `BakedRailRenderer`：手持轨道工具时保持烘焙存活（原先 10–30 秒不绘制即全部淘汰，收起工具后整片重烘焙）；空批次 600 帧后从表中移除；失效 Rail 的 `UNBAKEABLE` 条目清理；每帧的 `readyBatches` 列表改为复用。
  - 调度绘制抛出后把 PoseStack 退回到原深度（一次 `transform` 推入、未 `popPose` 的绘制会让本帧之后的全部绘制（包括原版）多一层姿态）；电梯 `tick` 逐个守卫。
  - 资源包编辑器：预览载具刷新时释放旧模型的 GL 缓冲与原生网格（每次编辑都重传整套，旧的一直活到下次完整重载）；OBJ 上传的模型部件此前在解析完成前读取（永远为空），现等待解析；`validatePanelTexture` 只查资源管理器，编辑器上传的遮雨罩 / 连接处贴图被全部丢弃——现也认上传表；`MinecraftModelResource` 补 `hashCode`；一个坏载具 JSON 不再中止同一文件其余标牌 / 轨道 / 物品 / 电梯的注册。
  - 显示屏文字缓存按载具 id（此前一个模型的部件被多列车共享，两列车每秒互相覆盖对方的目的地文字）。
  - `SimulationConflicts` 在服务器停止时清空（单人重载后旧模拟器的冲突被并入新世界）；`MTR#isChunkLoaded` 负坐标的区块计算（`/ 16` 向零取整）；`randomString()` 不再每次 `new Random()`；OBJ 每顶点的 `new Color` 改为常量。
  - Rust：`wrxr` 发布配置 `opt-level = 3`、`lto = "fat"`、`codegen-units = 1`；每个 `wr_*` 入口以 `catch_unwind` 包裹（panic 不再穿过 `extern "C"` 边界中止进程，返回各自的失败值）；`wrcore_*` 入口把 C++ 异常转为 poison 回复而非展开进 Rust 帧；帧快照不再每帧零填充整个绘制列表。
- **原生 C++ 构建与底层优化**：Release 显式 `-O3 -DNDEBUG`（MSVC `/O2`）+ LTO；新增仅改变代码生成、不改变任何浮点结果的标志（`-fno-math-errno`、`-fno-trapping-math`、`-fomit-frame-pointer`、`-fdata-sections`/`-ffunction-sections` + `--gc-sections`（ELF）、`-fno-plt`、`-fvisibility=hidden` + `-fvisibility-inlines-hidden`——Java 只查找 Rust `#[no_mangle]` 的 `wr_*` 与显式 default 可见的 JNI 入口），全部经 `check_cxx_compiler_flag` 探测，不加 `-ffast-math`/`-Ofast`/`-march`（会改变与 Java 微分测试比对的浮点结果；`WRVK_ENABLE_NATIVE` 仅供本机基准）。OBJ 解析器 / 网格构建：纯 ASCII 文档零拷贝解析、按行视图读取、一次预扫描统计 v/vt/vn/f 精确 `reserve`、栈上缓冲的 `strtof`（去掉每个分量一次堆分配）、每面索引列表复用、组索引缓存替代逐面线性查找、`string_view` 键的哈希集合、按组键 → 桶的哈希查找、结果缓冲一次分配直接打包（去掉 100k 顶点模型约 2.4 MB 的二次拷贝与临时 vector）、放置副本改为单遍移动合并；`wrvk` 录制路径每项一次哈希查找、纹理上传队列原地压缩、每帧 UBO 只清零填充字节。本机 GCC 14 `-O3` 微基准（合成 OBJ，`wr_obj_keys_load` 503 → 485 ms，builder 2.3 s → 2.2 s，组内噪声 ±5%），结果与基线逐字节一致（`wrobj_tests` 198 项通过，旧新二进制对照输出一致）。无法在本机验证：CMake 在非 Linux 工具链上的行为、Rust 改动的编译（无 cargo）与 `wrvk_tests` / `wrxr` 套件，均交由 CI。

本地完成 Java 语法（java-parser）与 Stonecutter 1.21.1 / 1.21.4 预处理校验、原生 C++ 的 `-O3` 全量编译与 `wrobj` ctest；所有运行时表现（夜间亮度、字体回退、指示牌出口、NeoForge 1.21.4 重载）未在游戏内实测，结论基于代码路径推断。

## 4.1.0-beta-2.yanyang.23 (2026-12-10)

- **指示牌「出口」重复显示修复（上游 issue #1492）**：车站出口按「标识 + 子编号」聚合——标识为单个字母（如 `A`）的出口本身就是聚合项，此前它既作为「父出口」又被原样列出：指示牌编辑列表与指示牌本身都显示两遍同一个出口，且编辑目的地后聚合贴片仍显示旧文本。`SignResource#getStationExits` 现在每个标识只生成一个聚合项（始终为副本，不再往车站的实时出口对象上逐帧累加目的地），子出口（`A1`）单独列出并仍计入聚合项。
- **站名牌 / PIDS / 路线图动态贴图在数据刷新后不更新或空白的修复**：`DynamicTextureCache` 以「资源纪元」丢弃过期的生成结果，但过期早退路径（任务开跑前、栅格化期间、排队登记时发生 `refresh()`）没有释放该键的「生成中」标记，这个键从此被永久视为生成中——已存在的贴图一直停留在刷新前的旧内容（例如车站改名后站名牌不更新），尚未生成过的贴图则一直返回透明占位。现所有过期/失败路径都经渲染线程释放标记（仅当没有更新的请求接管该键），并恢复上游语义：一次刷新只调度一次重生成，失败不再逐帧重试。
- **列车碰撞箱贴合车体几何（碰撞箱不再由地板外推常量估算）**：模型构建时按与地板/门位完全相同的 `ModelPropertiesPart#addBox` 摆放映射累加每个部件在每处摆位的顶点（即骑乘地板、门位与贯通道位置所在的车厢坐标系），得到车体包围盒（`BuiltVehicleModelHolder#bodyBounds` → `VehicleResourceCache#bodyBounds`，按车辆声明的长/宽/连接缓冲包络夹取，防止资源包的游离辅助元素撑出隐形墙）。碰撞壳体现在以车体包围盒加 0.02 格余量为准，竖向始终覆盖地板，不再使用「侧墙 0.5 / 车端 0.5 / 车底 0.75 / 车顶 1.25」的常量外推；没有任何几何的模型回退到旧的按地板外推的壳体。开门时的门位走廊掏空逻辑不变。
- **持司机钥匙接触列车即可上车**：车体成为实体后，车门关闭的列车连司机也无法进入（钥匙解锁的上车点都在壳体后面）。现手持可上车钥匙（`canBoardAnyVehicle` 或车辆允许手动驾驶）的玩家，在列车静止时接触某节车厢的碰撞箱（0.5 格内），会被直接上车到该车厢距接触点最近的地板；下车后 3 秒内不重复触发（关门下车时玩家会被推出车体而恰好贴着壳体）。原有开门走入的上车流程不变。
- **同步上游官方仓库自本 fork 创建以来的更新——`rain-cover` 分支的车辆遮雨罩（`WEATHER_COVER` 部件类型）**：上游 `stonecutter` 线（本分支的基线 `f05d99ef`）自 2026-07 起没有新提交；官方仓库 2026-12 在 `rain-cover` 分支合并了 PR #1441（车辆遮雨罩）。已移植：`PartType#WEATHER_COVER` 与 `ModelPropertiesPart` 的收集、`VehicleResourceCache#weatherCoverBoxes`、客户端 `VehicleWeatherCover`（按 tick 缓存车厢位姿，不可变快照供任意线程读取）、刷子手持时的遮雨罩可视化（`RenderVehicleHelper#renderWeatherCover` / `#isBelowWeatherCover`）、Resource Pack Creator 的部件类型选项，以及上游为 155 个内置车辆属性文件新增的遮雨罩部件（逐文件与上游基线比对后原样移植）。原版 mixin 没有照搬：上游重定向的是渲染器内部调用（1.21.1 与 1.21.4 形状不同——1.21.4 把天气渲染移进了 `WeatherEffectRenderer` 并给降水查询加了海平面参数），本移植改为在两条版本线共用的唯一漏斗 `Biome#getPrecipitationAt` 上注入（按 Stonecutter 版本切换描述符，已对照 1.21.1 / 1.21.4 的反编译源码确认）：遮雨罩下返回 `NONE`，雨幕、溅落粒子、雨声以及 `Level#isRainingAt` / `Entity#isInRain` 一并生效。专用服务器不加载该客户端 mixin 配置；单人游戏的内置服务器共享同一快照（罩下即无雨，语义一致）。
- **轨道贴图斜向拉伸 / 白色三角面修复**：`BakedRailRenderer.Recorder` 在 `addVertex` 时就写入了当时的颜色/UV/光照快照，而 `VertexConsumer` 的契约是「先 `addVertex` 开始顶点，随后 `setColor`/`setUv`/`setLight`/`setNormal` 设置该顶点」。结果每个记录顶点都携带了**前一个顶点**的属性，最后一个顶点的属性从未写入：重放到 VBO 后整条轨道的纹理采样整体偏移一个顶点，表现为枕木木纹斜向剪切、段间伸出白色/浅色拉伸面；光照与法线同样错位。现改为提交式记录（`addVertex` 先提交上一顶点，属性设置写入当前顶点，`replay` 前 `commit` 收尾），并在统计顶点数前对所有记录器 `finish()`，使顶点上限核算也包含末顶点。这是 yanyang.22 引入烘焙后的纯 OpenGL 回归。
- **APG 底部门裙（中部小斜面）贴图错误修复**：`MODEL_APG_BOTTOM` 的第三块 cube 是一个绕 X 轴 −45°、16×2×1 的底部门裙，其 `texOffs(0, 0)` 落在 `apg_door_bottom_{left,right}.png` 的 (0,0)–(17,3) 逻辑区域——该区域在两张贴图中均为 `alpha=0` 的透明留白（门体玻璃区），因此门裙以透明/灰色楔形从门体伸出。贴图底部有效灰带仅约 0.75 个逻辑单位高，无法容纳 2 单位高的门裙，故移除这块无可见纹理的辅助几何而非做越界 UV 重映射。

本地完成 Java 语法与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验、全部改动 JSON 的解析校验与 155 个车辆属性文件与上游基线的逐字节比对；四目标模组构建、七平台原生库、TSC Gradle 测试与其余 ctest 由 GitHub Actions 验证。指示牌出口、动态贴图刷新、碰撞箱贴合、接触上车与遮雨罩的运行时表现未在游戏内实测，结论基于代码路径推断（出口聚合对照上游 issue #1492 复现步骤，遮雨罩 mixin 的目标方法签名对照 1.21.1 / 1.21.4 反编译源码逐一确认）。

本版所有性能相关结论均为渲染代码路径与调用次数推断，未进行实机帧时间基准测试。

## 4.1.0-beta-2.yanyang.22 (2026-12-05)

- **电梯轿厢错位修复**：fork 从 YanYang 4.0.5 移植的轿厢模型在 `renderPart` 中覆写 `ModelPart.x/y/z` 时丢掉了作者为所有根部件设置的 `PartPose.offset(0, 24, 0)`（用于抵消 `render` 里的 `translate(0, -1.5, 0)`，该平移在翻转的坐标系中实际向上 1.5 格）。结果整个轿厢比骑乘地板高出 1.5 格：玩家脚底（逻辑地板 y=0）落在可见轿厢地板下方 1.5 格，天花板在 y=4.5，轿厢内显示屏反而位于轿厢地板高度。现按部件记录并在每次摆放时叠加作者偏移：地板 y=0、墙到 y=2/2.5、天花板 y=3（轿厢内高恰为电梯高度），与骑乘地板、开门检测、显示屏对齐。
- **轨道静态几何烘焙**（`BakedRailRenderer`，本版重构为按区域合并的共享静态 VBO）：轨道不会移动，但此前每帧都完整重算——默认轨道每 0.5 格分配一个捕获十余个坐标的渲染 lambda、查询两次光照并写 8 个顶点；3D 轨道模型每格分配一个变换对象、做偏航/俯仰/倾斜三角函数、查询光照并排入一个模型实例。数百条在视野内的轨道意味着每帧数万段/实例。现在每条轨道的几何与逐段光照只计算一次，并按 512 格空间锚点把同 (贴图, 渲染阶段, 图元模式) 的所有轨道顶点拼接进同一个静态 VBO；每帧每个 (区域, 桶) 一次绘制，稳态零 CPU 顶点重放。烘焙按帧分摊预算、总顶点数设上限、离开视野后 LRU 释放；烘焙光照按 4 秒错峰重采样，变化时标记区域批次为脏并在预算内原子重建（旧 VBO 继续绘制到新 VBO 发布，无闪烁/缺画）。资源重载/换维度/切换默认 3D 轨道设置时整体失效。手持轨道工具时的彩色/闪烁轨道、单向箭头、信号线、节点与统计保持动态路径。
- **停站车门扫描缓存**：`checkAndOpenNearbyDoors` 对每个车门扫描约 45 个方块（站台方块、未锁定的屏蔽门/安全门），此前对每节停站车厢的每个门每帧重复一次——开门待发的列车每帧做数十次逐位相同的扫描，多列车同框的繁忙车站每帧数万次方块查询。现按精确输入缓存扫描结果（车门 AABB + 车厢位姿，停站时逐位稳定），0.5 秒刷新以吸收世界改动与门锁切换；门值仍每帧推送到缓存中的每个屏蔽门方块实体（屏蔽门在最后一次刷新后会自动关闭）。电梯同样受益。
- **环境分类修正**：项目按三种渲染环境组织全部渲染路径——(1) 纯 OpenGL（原版 GL 后端，含 Iris：Iris 包装原版着色器程序而非翻译 GL）；(2) **Vulkan**（VulkanMod 翻译管线，**Beryl 是其上的光影层**——重定向 VulkanMod 的实体族管线并驱动自己的渲染 pass，不是独立渲染器，无法脱离 VulkanMod 运行；关闭时走原生 wrvk 录制器，开启时走 Java 渲染器经 Beryl 管线着色）；(3) Radiance（Vulkan C++ 渲染器，替换整帧并捕获 `RenderType.draw`）。此前文档把 Beryl 与 Radiance 并列为"第三种环境"，`renderModel` 的 Beryl 判定也未以 VulkanMod 为前提。现统一修正：`VulkanCompat` 类文档明确三环境定义；合批谓词不再单列 Beryl 项（由 VulkanMod 项覆盖，行为不变）；`renderModel` 的 Beryl 判定与 `render()` 的过渡检测一致改为以 VulkanMod 为前提。
- **Iris 与纯 OpenGL 同路径**：fork 逐实例走 `drawWithShader` 的原因只是 VulkanMod/Beryl 的逐绘制管线绑定；Iris 包装的是原版着色器程序（保留 `MODEL_VIEW_MATRIX`/`COLOR_MODULATOR` 字段与 `setDefaultUniforms`/`apply` 约定），原版在 Iris 下的组级 uniform 路径是精确且经过大量用户验证的。Iris（无论是否加载光影包）现与纯 GL 一样走组级 uniform 路径且不再启用多实例合批——每实例成本降为两次 uniform 写入与一次裸绘制，合批的 CPU 顶点重放在该环境下不再划算。

- **纯 OpenGL（原版 GL / Sodium / Iris）相对原版 4.1.0-beta-2 的帧时间回归根因修复**：上一版烘焙为每条轨道创建独立的 `NewOptimizedModel`，再逐条送入 `MainRenderer#renderModel`。该入口对每个 (模型, 渲染阶段) 组执行一次 `RenderType#setupRenderState` → `setDefaultUniforms` → `apply` → 绘制 → `VertexBuffer.unbind` → `clearRenderState`，于是每帧的状态切换与绘制次数从原版共享 `BufferBuilder` 路径的 O((贴图, 图层) 桶数) 变成 O(可见轨道数 × 桶数)；Iris 加载光影包时每次 `apply` 还需同步其自定义 program 的 uniform/UBO，代价进一步放大。这与用户报告的 1.21.1 NeoForge + Iris + Sodium 环境下「比原版更严重的卡顿、掉帧」一致。现改为按区域合并的共享静态 VBO（见上一条），绘制与状态切换次数回到原版同阶，同时保留「几何/三角函数/光照只算一次」的收益。顶点以相对区域锚点的坐标存储，绘制时由 `StoredMatrixTransformations` 施加「锚点 − 相机偏移」平移，避免把世界绝对坐标写进 float 顶点造成远距离精度抖动。
- **烘焙一致性与帧预算缺陷修复**：(1) 每个区域批次精确记录其 VBO 中实际包含的轨道集合，一条轨道只有在所有桶都已进入就绪批次时才交给烘焙路径，否则整条走动态路径，避免新增轨道入屏时的半绘制/双绘制；(2) 光照重采样或轨道编辑只把批次标记为脏，旧 VBO 继续绘制到新 VBO 原子发布后才关闭旧缓冲，不再闪烁或缺画；(3) 顶点总量超上限或重烘焙失败时按 120 帧/4 秒退避，此前超上限的新轨道每帧都会完整重走几何、重新录制并丢弃，重烘焙失败则每帧重试完整 walk，二者都是周期性帧时间尖峰；(4) 首次烘焙、脏批次重建与光照重采样共用每帧 2 ms 预算，单帧最多重建 8 个批次，未就绪的轨道暂时由动态路径补齐；(5) 重烘焙的顶点计数改为「减去旧值再加新值」，修复重复累加导致顶点上限误判；(6) 堆内记录与 GPU 缓冲双份顶点总量上限由 400 万收紧到 200 万（NEW_ENTITY 每顶点 36 字节，约 150 MB 上限）。
- **Radiance 捕获路径保留逐段烘焙光照**：Radiance 下 `NewOptimizedModel` 不创建 GL 缓冲，改为捕获 `RenderType.draw(MeshData)` 并每帧重放顶点；原 `CapturedVertexConsumer#setUv2` 会把顶点流里的 lightmap 统一覆写为「每实例光照」，使烘焙轨道的逐段明暗被压平成一个值。烘焙模型现带 `bakedLight` 标记，重放时直接转发已烘焙的逐段 lightmap；普通逐实例模型行为不变，共享适配器在 `finally` 中复位标记以免污染后续绘制。
- **原生 C++ 构建：按编译器能力自动选用最高语言标准并启用 LTO**：`native/CMakeLists.txt` 把 C++17 保留为最低要求（CI 覆盖 Android NDK clang、AppleClang、MSVC 等异构工具链），再用 `check_cxx_compiler_flag` 依次探测 `-std=c++26` / `-std=c++2c` / `-std=c++23` / `-std=c++2b` / `-std=c++20`（MSVC 为 `/std:c++23` / `/std:c++20`），取编译器实际接受的最高档；旧工具链自动回退，不破坏七平台构建。同时用 `check_ipo_supported` 在支持时开启 Release 的 LTO/IPO，并提供 `WRVK_ENABLE_LTO` 开关。需要说明：语言标准档位本身不改变机器码质量，代码生成层面的可量化收益来自 Release 优化选项与 IPO（后者至少减小产物体积）；选用最高档是为了让解析/网格热路径可用 `constexpr` 数学、`std::span`/`string_view` 与新版标准库实现，而非宣称标准号带来帧率提升。本机 GCC 15.3.0 实测（`wrobj_tests` 各运行 30 次）：`-O3 -flto` 下 `-std=c++17` 平均 18.6 ms、`-std=c++26` 平均 18.5 ms；同为 C++26 时关闭 IPO 平均 18.3 ms、开启 IPO 18.4 ms——两组差异都在测量噪声内，C++26 不劣于 C++17，因此选择编译器支持的最高档不牺牲执行性能；开启 IPO 后可执行文件由 429,564 字节降至 395,706 字节（−7.9%）。该微基准只覆盖原生解析/网格用例，不代表游戏帧率。
- **TSC（`tsc-1.21.x`）数值边界修复**：`Utilities#circularClamp(double)` 此前只校验 `value` 与 `min` 有限，`totalDegrees` 为 NaN、`max` 为无穷或计算结果为非有限值时会把 NaN 传播进轨道倾角/时序计算；`circularClamp(long)` 的 `totalDegrees * ceilDiv(...)` 与 `min - result` 在极值下可静默 long 溢出并把结果钉到窗口边界。现补齐全部输入的有限性检查、用 `Math.addExact/subtractExact/multiplyExact` 保护整数路径并在溢出时安全回退；新增单元测试覆盖 NaN/Infinity、整数溢出与正常环绕。两个构建工作流中钉住的 TSC 提交由 `8713f624dbe2a2708d841ba3e902dcf4e72e5eb5` 同步更新为 `f216f168c4d42005f45384c45526f78f91ec545b`。
- **其他审查修复**：`RenderRails#renderRailStandard` 的烘焙接线注释与实际批次语义对齐；`BakedRailRenderer` 移除不再使用的 GL 资源生命周期代码与未使用 import。已复核 `RenderVehicleHelper` 的门扫描缓存（LRU 上限 4096、500 ms TTL、门值仍每帧推送）、`NativeRuntime#initialise` 的每帧常量短路、`MainRenderer` 的逐 (模型, 阶段) 异常守卫与原生录制器 `finally` 提交，未发现新的功能回归。

本版所有渲染性能结论均基于渲染代码路径与调用次数的推断，未进行实机帧时间基准测试。本地完成 Java 语法与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验、TSC 的 Gradle 单元测试、原生 C++ 的 CMake 配置与编译（GCC 15.3.0、C++26、LTO）及 `wrobj` ctest；四目标模组构建、七平台原生库与其余 ctest 由 GitHub Actions 验证。Windows 本机 Rust 默认目标为 MSVC ABI，与 MinGW 链接用例不兼容，故 `wrvk` 链接与 Rust 传输测试交由 CI 的 Windows / Linux 作业完成。

## 4.1.0-beta-2.yanyang.21 (2026-12-03)

- 修复纯 OpenGL 环境下的严重卡顿（相对原版 4.1.x 的帧率回归，yanyang.19 引入）：多实例合批在 VulkanMod/Beryl/Radiance/Iris 管线下是赚的，但在纯 GL 下每帧在 CPU 重写并重传全部合批顶点——繁忙线路网络下每帧数 MB。合批现在按渲染后端门控，纯 GL 回退原版逐实例直绘；另附一批渲染线程开销削减（整车距离早退、流式分配消除、桶级缓冲查找、静止车厢与电梯扫描去抖）。
- 纯 OpenGL 下模型直绘恢复原版 4.1.x 的组级 uniform 设置（`NewOptimizedModel#begin` + `#renderBound`）：帧级 uniform（投影、雾、屏幕尺寸、采样器）每个 (模型, 图层) 组只设一次，每实例仅写模型视图与颜色调制两个 uniform 后裸绘制。此前每个实例都走 `drawWithShader` 全量重设，繁忙网络下每帧数万次冗余 GL 调用——这是合批之外第二处纯 GL 帧率回退。VulkanMod / Beryl / Radiance / Iris+光影包仍走 `drawWithShader`（逐绘制管线绑定是这些后端正确渲染的前提）。
- Iris 探测改为运行时判定光影包是否实际加载（`VulkanCompat#isIrisShaderPackActive`，经 Iris 公开 API `IrisApiV0`）：Iris 已安装但未加载光影包时是原版 OpenGL 透传，现按纯 GL 处理（与原版同路径、更快）；加载光影包后才启用合批与 `drawWithShader`。
- 模拟核心（TSC）依赖升级至 `8713f62`：含此前已验证的 TSC 全仓稳定性审计（模拟步逐实体隔离、坏车辆/路径数据不再冻结整个维度、保存文件 O(n) 写入 + 原子替换、`circularClamp` O(1) 等）；与原版 TSC 热路径逐项对照无每 tick 回退。
- 全仓库稳定性审计落地（16 文件）：单个坏模型/坏资源/坏声音配置不再中断整帧渲染或整个资源包加载；电梯无当前楼层、坏损列车网络数据、未知包 id 等边界不再崩溃渲染线程；HTTP 连接加超时。

## 4.1.0-beta-2.yanyang.20 (2026-11-27)

- 修复 yanyang.19 引入的 OBJ 轨道模型碎裂（含默认 3D 轨道，OpenGL 与 VulkanMod/Beryl 均受影响）：合批回放把三角形流写入四边形缓冲导致几何错乱。OBJ 网格现以退化四边形回放，并运行时探测目标图层模式，模式不匹配时自动回退逐实例绘制，绘制正确性与合批性能同时保留。

## 4.1.0-beta-2.yanyang.19 (2026-11-21)

- 资源包缺失的风挡/护栏贴图不再花屏或令 VulkanMod 崩溃渲染线程（丢弃引用，仅记录一次日志）。
- 单个异常绘制按（贴图, 图层）跳过并记录，不再中断整帧渲染。
- 一帧内重复 ≥3 次的小网格（轨道段、共享车厢部件、逐车厢脚本模块）合并为单次绘制调用。

## 4.1.0-beta-2.yanyang.18 (2026-11-14)

- 渲染、Vulkan 原生管线（协议 v3）、乘客模拟与 NeoForge 打包的批量修复；详见 `docs/AUDIT_2026-11-14.zh-CN.md`。

## 4.1.0-beta-2.yanyang.17 (2026-11-03)

- 全部 Radiance 版本（0.1.0–0.1.6）可安全同载：0.1.6 之前版本打开 MTR 界面不再崩溃 JVM，改为双语升级提示。

## 4.1.0-beta-2.yanyang.16 (2026-11-02)

- 落到静止列车车顶可正常站立（按入箱方向解算）；NeoForge 版可在 VulkanMod 移植版下运行（含纹理路由）；mods.toml 依赖声明修复；Radiance 检测（原生管线正确关闭）。

## 4.1.0-beta-2.yanyang.15 (2026-11-01)

- 碰撞箱兼容 Lithium（`Entity#move` 尾部兜底解穿插）；手机观看姿势重做；日志与缓存边界修复。

## 4.1.0-beta-2.yanyang.14 (2026-11-01)

- AI 乘客半尺寸根因修复（`EntityModel.young` 构造默认值）；列车完整碰撞箱，行进中可撞飞前方玩家。

## 4.1.0-beta-2.yanyang.13 (2026-11-01)

- AI 乘客碰撞箱（`EntityGetter#getEntityCollisions`）；行走动画贴合地面并平滑；启动崩溃热修（接口 mixin 声明）。

## 4.1.0-beta-2.yanyang.12 (2026-10-31)

- 乘客模型年龄变化与手机姿势；站台/车厢乘客渲染与动画缓存优化。

## 4.1.0-beta-2.yanyang.11 (2026-10-31)

- VulkanMod 下灯带/灯组经信标管线渲染错乱修复（改走 NEW_ENTITY 图层）；渲染与模拟多项修复。

## 4.1.0-beta-2.yanyang.10 (2026-10-30)

- 渲染管线与乘客模拟批量修复；详见当期发布说明。

## 4.1.0-beta-2.yanyang.9 (2026-10-30)

- 原生管线与渲染、碰撞、乘客、声音批量修复；详见当期发布说明。

## 4.1.0-beta-2.yanyang.8 (2026-10-29)

- Beryl 下车辆与静态模型的暖色泛光根因修复（烘焙光照 `pack(0,15)`，ColorModulator 中立化）；乘客光照上限降至 4。

## 4.1.0-beta-2.yanyang.7 (2026-10-27)

- Beryl 切换硬崩溃深层修复（60 帧过渡宽限窗口）；Beryl 下乘客泛光根因（实体着色器平方发光公式）。

## 4.1.0-beta-2.yanyang.6 (2026-10-26)

- 会话中途关闭 Beryl 光影的驱动级崩溃修复（原生管线会话内闩锁关闭）；车厢乘客泛光修复（按位置采样光照）。

## 4.1.0-beta-2.yanyang.5 (2026-10-26)

- AI 乘客皮肤改用 102 个正版账户皮肤池（确定性分配、磁盘缓存、离线回退、64x32 旧格式精确转换）；原生管线消息格式与资源泄漏修复；渲染/内存/声音/模拟批量优化。

## 4.1.0-beta-2.yanyang.4 (2026-10-24)

- 乘客年龄变化与手机姿势；BVE 声音修复（计划轨道重复播放、轮缘啸叫）；Vulkan 协议 v2（OBJ/BlockBench 全原生渲染）；UniversalCraft 界面 VulkanMod 安全化；Beryl 下模型位置正确。

## YYMTR-4.1.0-beta.3 (2026-10-23)

- 原生 Vulkan 管线覆盖全部 8 平台并经 CI 校验内嵌；VulkanMod 0.6.7 兼容与安全回退。

## YYMTR-4.1.0-beta.2 (2026-10-22)

- Rust/C++ 原生 Vulkan OBJ 管线首次随发布携带。
