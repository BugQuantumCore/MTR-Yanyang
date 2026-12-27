# MTR-Yanyang 4.1.0-beta-2.yanyang.29

适用：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。完整说明见 `CHANGELOG.md`，摘要如下。

## 资源包创建器与网站（C1–C9）

- C1/C8：`website` 构建改为 `--base-href /creator/`；`DataService.getUrl` 改用站点根 `/mtr/api/creator/*`，修复页面资源与 API 路径错误导致的空白/无法打开。
- C2/C9：缺失的非 `index.html` 资源返回 404；只剥离一次 `/creator/` 前缀；拦截 `..` 路径；异常返回 500。
- C3：新增 `verifyResourcePackCreatorWebsite` 构建校验并挂到 `shadowJar`，保证 MTR 创建器网站真正嵌入。
- C4：上传 zip 校验后再重置，且转换失败也保留会话；错误响应为带原因的 JSON。C5/C6 复核已修；C7 错误信息显示改进。

## 渲染/性能/工具（H2、R10、R20、L2–L6）

- R10：新增可选 Sodium `VertexBufferWriter` 兼容（JDK 动态代理同时实现 `VertexConsumer` 与接口，兼容 0.8 `sodium$push` / 0.6 `push`，解码 36 字节 EntityVertex），不引入编译/打包依赖，未安装 Sodium 自动回退。
- H2：地图瓦片改为 1.5 ms 时间预算切片、可变 BlockPos 与原始 RGB，消除逐像素分配。
- L2：乘客在线皮肤默认关闭（opt-in）。R20/L3/L5/L6 复核已修复。

## TSC（S7/S9/S11）

- S7：轨道空间网格索引 + 客户端范围查询；Home 无客户端时跳过广播。
- S9：立即部署使用与正常 tick 相同的双代车辆位置表，遵守信号与其他列车。
- S11：depot、siding 车辆位置、乘客缓存恢复逐项容错。

## AI 乘客 = 真正的 `minecraft:player`

- 客户端：`AiPassengerEntity extends RemotePlayer` 注册进 `ClientLevel`（实体存储 + `players()`），稳定 UUID/名称、`PassengerSkinManager` 皮肤、无客户端 tick/物理；抑制原版自动绘制避免与 MTR 渲染重复；`AiPassengerEntityManager` LRU/清理。
- 服务端：`ServerAiPassengerManager` 每 2 tick 在模拟器线程快照真实玩家 96 格内最多 64 名乘客，创建 Fabric/NeoForge `FakePlayer` 子类（真正的 `ServerPlayer`，`minecraft:player`）加入 `ServerLevel` 实体存储与 `players()`；`broadcastToPlayer=false` 不向真实客户端发包、不存档、60 tick 过期移除并清理 `PlayerList` 缓存。
- 语言/通信：实体集成以 Java 实现以避免逐帧跨界开销并兼容 JDK 21；现有 C++/Rust 原生管线继续 FFM，无 JNI。

## 验证

- 本地 TSC 编译 + 全部单测通过；Java 语法 + Stonecutter 1.21.1/1.21.4 预处理校验通过；JSON 校验通过。
- CI 四目标构建、七平台原生构建与网站嵌入校验；未在游戏内实测。
