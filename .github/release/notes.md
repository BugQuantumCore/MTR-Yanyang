# MTR-Yanyang 4.1.0-beta-2.yanyang.21

适用组合：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。

此版本修复纯 OpenGL 环境下相对原版 MTR 4.1.x 的帧率回归（用户实测 ≤25 FPS、原版流畅），并落地全仓库稳定性审计。构建与测试全部在 GitHub Actions 执行，没有在本地构建、测试、运行游戏或进行性能基准。发布附件的具体来源、构建 run、提交 SHA 和 SHA-256 以 release 随附的构建来源清单及校验和为准。

## 纯 OpenGL 帧率回归修复

yanyang.19 引入的两处在 Vulkan 环境（VulkanMod 翻译管线，含其 Beryl 光影层）、Radiance 与 Iris 光影包下有益、但在纯 OpenGL 下反而拖慢帧率的机制，现在都按渲染环境门控：

- **多实例合批按渲染环境门控**：合批把同一网格的全部实例在 CPU 上逐顶点重写进共享缓冲并整体重传，以换取更少的绘制调用。在逐绘制都要往返管线分发的翻译/重定向管线下这是净赚；在纯 OpenGL 下原版的静态 VBO 逐实例直绘近乎免费，而合批让繁忙线路网络每帧重写并上传数 MB 顶点。合批现在仅在 Vulkan 环境（VulkanMod，含其 Beryl 光影层）、Radiance，以及 Iris（已加载光影包）驱动帧时启用，纯 OpenGL 回退原版逐实例直绘。
- **模型直绘恢复原版组级 uniform 路径**：合批关闭后，直绘此前仍把每个实例送进 `drawWithShader`——每次绘制重设整套默认 uniform（投影、雾、屏幕尺寸、采样器）。原版 4.1.x 每个 (模型, 图层) 组只做一次全量设置，每实例仅写模型视图与颜色调制两个 uniform 后裸绘制。纯 OpenGL 现在走原版路径；Vulkan 环境（VulkanMod，含其 Beryl 光影层）、Radiance 与 Iris+光影包保留 `drawWithShader`，因为逐绘制的管线绑定是这些环境下正确渲染的前提。
- **Iris 精确探测**：改为运行时判定光影包是否实际加载。Iris 已安装但未加载光影包时是原版 OpenGL 透传，现按纯 OpenGL 处理（此前被当作翻译管线而慢于原版）。

同批落地一批渲染线程开销削减（多数路径快于原版）：整车距离早退、逐车变换列表的流式分配消除、桶级缓冲查找、乘坐玩家插值 O(1)、静止车厢碰撞箱跳过重建、电梯井道扫描去抖（原全局 TTL 使所有电梯的递归扫描每 2 秒挤进同一帧）。

## 全仓库稳定性审计（16 文件）

- **MainRenderer**：`renderModel` 拆分为逐 (模型, 图层) 守卫，单个坏模型（已释放缓冲、贴图绑定失败、坏位姿）不再拖垮整帧世界渲染；原生录制器在 finally 中提交或清空；直绘路径的图层 GL 状态与位姿栈在 finally 中恢复。
- **NewOptimizedModel**：`renderCaptured` 失败时完成共享 Tesselator 构建；`releaseAll` 逐缓冲容错关闭。
- **边界修复**：无当前楼层的电梯、空电梯资源列表、越界的乘坐车厢索引、未知包 id 记日志而非 NPE；BVE 声音配置逐行解析容错；资源包加载逐项守卫；Wikipedia 车辆选择器标题 URL 编码与响应校验；`openConnectionSafe` 加连接/读取超时；动态贴图生成失败不再把 key 永久卡在 generating。

## 模拟核心（TSC）

TSC 依赖由 `6018768` 升级到 `8713f624dbe2a2708d841ba3e902dcf4e72e5eb5`，带入 TSC 全仓稳定性审计：模拟步逐实体隔离（单个坏车辆 / 路径 / 电梯不再冻结整个维度的 HTTP 与消息队列）、路径外车辆返回车库、发车频率 / 加速度 / 种群等除零与无界循环守卫、`circularClamp` O(1)、保存文件 O(n) 写入 + 临时文件原子替换、HTTP 请求体上限与错误响应。与原版 TSC 热路径逐项对照无每 tick 回退。

## 发布检查

发行流程要求来源是 `1.21.x` 上成功的完整原生 push 构建，并核对其源码 SHA。四个发行 JAR 必须包含与该运行原生产物逐字节一致的八份平台库及六个 shader；release tag 指向该构建的源码提交，而不是后续发布配置提交。

原生平台目录包括 Windows x64/ARM64、Linux x64/ARM64、macOS ARM64、Android ARM64、iOS ARM64 和 iPadOS ARM64。iPadOS 使用 iOS 库的副本，不是独立设备测试。

**macOS arm64 库的构建方式变更**：GitHub 托管的 arm64 macOS runner 在本版准备期间连续 4 次无法分配（排队 15 分钟后被平台取消，与代码无关），而发行验证器要求该 job 成功。macOS arm64 库现改为在 Intel macOS runner 上交叉编译（与既有 iOS job 同机制），产物仍为 arm64 Mach-O，并由校验步骤强制：arm64 架构、macOS 平台、最低系统版本 15.0、无 iOS 框架泄漏。该平台的 `ctest` 因此不再在 CI 运行；同一 C++/Rust 源码的原生测试仍在 Linux x64/arm64 上运行，且原生库源码自 yanyang.20 以来未改动。

## 使用与验证边界

- 根据 Minecraft 版本和加载器选择对应的 JAR，替换旧版模组文件，避免同时保留多个 MTR-Yanyang 版本。
- 帧率修复的核心判断（合批与逐实例 `drawWithShader` 在直连 GL 下有害）来自渲染路径与原版源码的结构对照；未做真实 GPU 帧时间基准，不能据此承诺具体 FPS 数值，请在实机验证。
- Vulkan 环境（VulkanMod，含其 Beryl 光影层）、Radiance 与 Iris+光影包下的渲染行为与 yanyang.20 一致；Iris 已安装但未加载光影包时按纯 OpenGL 环境处理。

## 本次发布的执行证据

- 源码提交：`4a85f766a04df29b3da98f062a256e2f4c15f279`。
- [完整原生构建、测试和四个发行 JAR 校验](https://github.com/BugQuantumCore/MTR-Yanyang/actions/runs/47228127818)。
- [Fabric/NeoForge × 1.21.1/1.21.4 构建与测试](https://github.com/BugQuantumCore/MTR-Yanyang/actions/runs/47228127681)。
- [发布来源校验器回归](https://github.com/BugQuantumCore/MTR-Yanyang/actions/runs/47228127761)：成功。
- 每个发行 JAR 已包含对应原生库；普通安装无需单独解压原生库 ZIP。
- `SHA256SUMS` 列出发行附件校验和；`build-provenance.json` 记录构建、源码、TSC、artifact 与内嵌库/shader 摘要。
