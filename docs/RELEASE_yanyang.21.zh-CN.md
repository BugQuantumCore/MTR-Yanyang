# MTR-Yanyang 4.1.0-beta-2.yanyang.21

适用组合：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。

## 纯 OpenGL 帧率回归修复（本次主修）

yanyang.19 引入的多实例合批渲染在 VulkanMod（含 Beryl 光影）、Radiance 与 Iris + 光影包管线下每次绘制都要往返一次管线分发，合并重放是净赚；但在**纯 OpenGL** 下，原版 MTR 的逐实例静态 VBO 直绘 + 单次 uniform 上传近乎免费，而合批把每个排队网格的全部实例在 CPU 上逐顶点重写进共享缓冲并整体重新上传——繁忙线路网络（大量轨道段、整列车共享的部件、逐车厢脚本模块）意味着每帧数 MB 的顶点写入与显存传输。这构成相对原版 4.1.x 的帧率回归（用户实测 ≤25 FPS、原版流畅），本版本修复：

- **合批按渲染后端门控**（`MainRenderer#isMultiInstanceBatchingBeneficial`）：仅在 Vulkan 环境（VulkanMod 翻译管线，含其 Beryl 光影层）、Radiance，以及 Iris 已加载光影包时启用；纯 GL 回退到与原版一致的逐实例直绘——实测最快配置。Iris 判定为运行时光影包探测（见下），不是单纯的类存在探测。
- **组级 uniform 路径**（`NewOptimizedModel#begin` + `#renderBound`，纯 GL 专属）：这是合批之外第二处纯 GL 帧率回退。合批关掉后，直绘路径仍把每个实例送进 `drawWithShader`——它为每次绘制重设整套默认 uniform（投影、雾、屏幕尺寸、线宽、采样器）再绘制；原版 4.1.x 则是每个 (模型, 图层) 组 `begin` 一次全量设置，每实例只写模型视图与颜色调制两个 uniform 后裸 `draw()`。繁忙网络每帧数千次实例绘制 × 每次约 25 次冗余 GL 调用 = 每帧数万到十余万次纯浪费。纯 GL 现在走原版路径（逐字照搬其调用序列）；Vulkan 环境（VulkanMod，含其 Beryl 光影层）、Radiance 与 Iris+光影包保留 `drawWithShader`，因为逐绘制的管线绑定是这些环境下正确渲染的前提（yanyang.11 之前的“列车模型渲染错误”正是裸绘制造成的）。
- 同帧批量落地一批渲染线程开销削减（见下），多数路径快于原版。

## Iris 精确探测

`VulkanCompat#isIrisShaderPackActive` 通过 Iris 公开 API（`IrisApiV0#getInstance` + `isShaderpackInUse`，兼容 `net.irisshaders` / 旧 `net.coderbot` 包名与方法名大小写变体）在运行时判定**光影包是否实际加载**，每帧一次：

- 已加载光影包 → 翻译管线，启用合批与 `drawWithShader`（与 yanyang.20 行为一致）。
- 已安装但未加载光影包 → 原版 OpenGL 透传，按纯 GL 处理（原版绘制路径，更快）。此前该配置会被当作翻译管线而变慢于原版。
- API 无法解析或探测抛异常（未知 Iris 构建）→ 保守视为已加载；异常一次性向锁存，不走反复反射。

## 模拟核心（TSC）依赖升级

构建工作流钉住的 TSC 提交由 `6018768` 升级到 `8713f624dbe2a2708d841ba3e902dcf4e72e5eb5`（`tsc-1.21.x`），带入已验证的 TSC 全仓稳定性审计：模拟步逐实体隔离（单个坏车辆 / 路径 / 电梯不再冻结整个维度的 HTTP 与消息队列）、路径外车辆返回车库、发车频率 / 加速度 / 种群等除零与无界循环守卫、`circularClamp` O(1)、保存文件 O(n) 写入 + 临时文件原子替换、HTTP 请求体 4MB 上限与 500 响应。与原版 TSC（上游自分叉以来仅有依赖更新机器人提交）逐项对照：`RailMath` 非 easing 插值热路径逐行一致，新增的 easing 曲线仅对使用新轨道形状的线路走预计算采样表；`Simulator` / `Vehicle` / `Passenger` / `Siding` 的变更均为 O(1) 守卫或异常隔离，无每 tick 回退。

## 三环境对照结论（fork vs 原版 4.1.x）

三种渲染环境（`VulkanCompat` 类文档有完整定义）：**纯 OpenGL**（原版 GL 后端，含 Iris——Iris 包装原版着色器程序而非翻译 GL）；**Vulkan**（VulkanMod 翻译管线，**Beryl 是其上的光影层**——重定向 VulkanMod 的实体族管线并驱动自己的渲染 pass，不是独立渲染器，也无法脱离 VulkanMod 运行）；**Radiance**（Vulkan C++ 渲染器，替换整帧并捕获 `RenderType.draw`）。

| 环境 | 原版 4.1.x | 本版 fork |
|---|---|---|
| 纯 OpenGL（含 Iris） | 组级 `begin` + 每实例 2 uniform；无合批；每帧 `putAll` 全量拷贝渲染队列；电梯每帧重建模型与井道扫描；无整车早退 | 与原版相同的组级绘制路径 + 桶级 `getBuffer` + 队列交换复用 + 电梯/碰撞箱/早退缓存；流式分配消除（yanyang.21 中 Iris 已加载光影包时另启用合批与逐实例 `drawWithShader`，因其对每次绘制有额外分发开销） |
| Vulkan（VulkanMod；Beryl 为其光影层） | 裸 `draw()`，管线可能陈旧（渲染错乱）；每实例 GL 翻译往返 | Beryl 关闭：原生 wrvk 录制器——车辆/轨道模型零 Java 逐绘制数学、零 GL 调用；无原生网格的模型走 `drawWithShader`。Beryl 开启：Java 渲染器经 Beryl 重定向的实体管线着色（原生录制会绕过 Beryl 的着色），合批减少绘制次数 |
| Radiance（Vulkan C++ 渲染器） | MTR 模型未被捕获（不可见/错乱） | 捕获路径（`RenderType.draw`）+ 合批，正确且绘制次数大减 |

此外 fork 修复了上游遗留的 `WorkerThread` 每 ~101 帧泄漏一个永不退出的剔除线程的问题（长会话越来越卡）。

## 渲染线程开销削减（与合批门控同批落地）

- **整车距离早退**：一次头部位姿插值即可证明整列出界（Manhattan 距离 + 2 倍编组长度保守界），出界列车不再计算逐转向架平滑位置。乘坐中的列车永不早退。
- **流式分配消除**：逐车构建变换列表的嵌套 stream 流水线（每 12 节编组每帧 ~25 次分配）改为普通循环，产物一致。
- **桶级缓冲查找**：`getBuffer` 由每次绘制一次提升为每个 (图层, 贴图) 桶一次，桶内共享同一 `RenderType` 实例。
- **乘坐玩家插值 O(1)**：由线性列表（随站台人流二次方增长）改为 UUID 键映射；快照到达时按值清理。
- **静止车厢碰撞箱跳过重建**：位姿与开门集逐位相同的车厢跳过整套壳体重建（每车十余次分配）；输入缓存随车辆的同一过期清理路径失效。
- **电梯扫描去抖**：电梯路径缓存由全局 TTL（所有电梯的递归井道扫描挤进同一帧，每 2 秒一次周期性卡顿）改为逐条目过期 + 抖动窗口 + LRU 逐出。

## 全仓库稳定性审计（16 文件）

- **MainRenderer**：`renderModel` 拆分为逐 (模型, 图层) 守卫的 `renderModelEntries`，单个坏模型（已释放缓冲、贴图绑定失败、坏位姿）不再拖垮整帧世界渲染；原生录制器在 finally 中提交或清空；直绘路径的图层 GL 状态与位姿栈在 finally 中恢复。
- **NewOptimizedModel**：`renderCaptured` 失败时完成共享 Tesselator 构建（坏网格不再卡死本帧后续捕获）；`releaseAll` 逐缓冲容错关闭。
- **边界修复**：无当前楼层的电梯、空电梯资源列表、越界的乘坐车厢索引、未知包 id 记日志而非 NPE；BVE 声音配置逐行解析容错；资源包加载逐项守卫；Wikipedia 车辆选择器标题 URL 编码与响应校验；`openConnectionSafe` 加连接/读取超时；动态贴图生成失败不再把 key 永久卡在 generating。

## 与上游 4.1.x 的关系

原版 MTR 视为已停止维护。本 fork 的纯 GL 绘制路径现在与上游 4.1.x 逐字一致（组级 uniform 设置 + 每实例两个 uniform），并在 CURRENT_RENDERS 帧间复用、轨道渲染距离裁剪、电梯模型与路径缓存、整车距离早退、Matrix4f/颜色表摊销等处快于上游。审计同时修复了上游遗留的 stream 分配 churn 与整车早退缺失（见 `docs/PERFORMANCE.md` 更新标注）。

## 发布检查

发行流程要求来源是 `1.21.x` 上成功的完整原生 push 构建，并核对其源码 SHA。四个发行 JAR 必须包含与该运行原生产物逐字节一致的八份平台库及六个 shader；release tag 指向该构建的源码提交，而不是后续发布配置提交。

**macOS arm64 原生库的构建方式变更（基础设施，非代码）**：GitHub 托管的 arm64 macOS runner 连续多次（本版准备期间共 4 次，均排队 15 分钟后以“未被 runner 获取 / 容量限制”被平台取消）无法分配，而发行验证器强制要求该 job 成功。`macos-arm64` 现改为在 Intel macOS runner 上交叉编译（`-arch arm64`，与既有 iOS job 同机制），产出仍是 arm64 Mach-O，并由新增的校验步骤强制：`lipo` 为 arm64、`otool` 平台为 macOS、最低系统版本 `minos 15.0`（与此前原生构建规格一致）、无 iOS 框架泄漏。权衡：该平台的 `ctest` 不再在 CI 中运行（Intel 主机无法执行 arm64 二进制）；同一 C++/Rust 源码的原生测试仍在 Linux x64/arm64 上运行，且原生库源码自 yanyang.20 以来未改动。job 名与产物名不变。

## 使用与验证边界

- 根据 Minecraft 版本和加载器选择对应的 JAR，替换旧版模组文件，避免同时保留多个 MTR-Yanyang 版本。
- 本次 GL 帧率修复的核心判断（合批在逐分发管线下有利、在直连 GL 下有害；每实例 `drawWithShader` 全量 uniform 在纯 GL 下是纯浪费）来自渲染路径与原版源码的结构对照；未做真实 GPU 帧时间基准，不能据此承诺具体 FPS 数值，请在实机验证。
- Vulkan 环境（VulkanMod，含其 Beryl 光影层）、Radiance 与 Iris+光影包下的合批行为与 yanyang.20 一致，无变化；Iris 已安装但未加载光影包时按纯 GL 环境处理（与原版一致）。
