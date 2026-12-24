# MTR-Yanyang 4.1.0-beta-2.yanyang.28

适用组合：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。

本版依据《MTR-Yanyang 1.21.x + tsc-1.21.x 全量复审报告（手动驾驶与 20 秒卡顿）》修复，完整逐条说明见 `CHANGELOG.md`。

## 手动驾驶修复（MD1–MD6）

- **MD1/MD6**：`VehicleRidingMovement.startRiding` 原先在 `ridingVehicleId` 赋值后才判断 `ridingVehicleId == 0` 才发送初始上车包，真实车辆/电梯永远不满足，服务端登车时不知道玩家已上车。现在新登车/换车厢时立即发送一次初始包，并同步 `isHoldingDriverKey` 与按键计数，初始包即带正确的 `isDriver` 标志。
- **MD2/MD3**：线程化模拟下首次上车校验的 250 ms 等待在模拟器繁忙/GC 时容易超时；上限提高到 1000 ms，并保留按服务端真实车辆位置（允许整列车长度）与电梯楼层位置的校验；客户端骑乘期间每秒重发骑乘状态，瞬时失败可重试。
- **MD4**：持钥匙按加速/制动但无法驾驶时显示提示（钥匙不匹配/过期、钥匙无驾驶权限、车辆未启用手动驾驶），3 秒节流，新增中英文翻译。
- **MD5**：本地玩家为 null 的过渡帧不再发送空 `ridingEntities` 包。

## 20 秒卡顿 / GC 修复（GC1–GC7）

- **GC2**：`CustomResourceLoader.RESOURCE_CACHE` 由无界 `ConcurrentHashMap` 改为有界 LRU（8M 字符 / 2048 条目，约 16 MB），超限单文件不缓存，重载清空；淘汰后按需重读，降低 MTR 在大资源包下对老年代的占用和对 Full GC 的放大。
- **GC4/GC5**：`PacketRequestData` 全量 ID 轮询由 500 ms 放宽到 2000 ms；分包待重组包数/缓冲上限适当收紧（每 scope 8 包/192 MiB，全局 128 包/512 MiB），单逻辑包 8192 分片上限保持以兼容大网络。
- **GC1/GC3**：日志 `jvm_gc_ms_delta=18422` 的直接触发源为第三方 JCM 原生脚本 `wr2a03`（171 MiB 上传/177 MiB 分配），MTR 模型/顶点数据按光照变体与 Radiance 捕获需要保留；建议按报告先禁用 JCM 隔离复现。
- **GC7/R10**：Sodium 顶点写路径提示仍为已知保留项（仅 Blockbench 静态烘焙一次性路径，需 Sodium 编译依赖）。

## 其他核对

- **H2**：地图瓦片自 yanyang.26 起已增量生成（每次 `getTile` 最多 4 列），不再同步执行 256×257 次世界查询。
- **R20**：节点候选扫描在 yanyang.27 已改为缓存 + 节流 + `MutableBlockPos`，本版重扫间隔由 10 帧放宽到 20 帧。
- **TSC S11**：`Siding#initVehiclePositions` 已逐车 try/catch 隔离；S7/S9 仍为既有架构项。
- **验证**：本地 Java 语法与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验；四目标构建、七平台原生构建与发布校验由 GitHub Actions 完成。运行时表现未在游戏内实测。
