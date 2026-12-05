# MTR-Yanyang 4.1.0-beta-2.yanyang.22

适用组合：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。

本版主线是修复**纯 OpenGL 环境（原版 GL 后端、Sodium、Iris，无论是否加载光影包）下相对原版 MTR 4.1.0-beta-2 的帧率回归**：yanyang.21 之后的轨道静态几何烘焙消除了每帧几何重算，却把每条轨道变成独立的模型绘制组，反而让状态切换与绘制调用次数随可见轨道数线性增长。此外包含烘焙一致性、Radiance 光照、原生 C++ 构建配置与 TSC 数值边界等审查修复。完整逐条清单见 `CHANGELOG.md`。

## 一、纯 OpenGL 帧率回归的根因与修复

**根因**：`MainRenderer#renderModel` 对每个 `(模型, 渲染阶段)` 组执行一次完整的
`RenderType#setupRenderState` → `shaderProgram.setDefaultUniforms` → `apply` → 绘制 →
`VertexBuffer.unbind` → `clearRenderState`。原版 4.1.0-beta-2 的轨道几何走共享
`BufferBuilder`，每帧绘制与状态切换次数与 `(贴图, 图层)` 桶数同阶；上一版烘焙为每条
轨道创建独立的 `NewOptimizedModel`（并按贴图/阶段/图元分桶），使次数变成
`O(可见轨道数 × 桶数)`。Iris 加载光影包时每次 `apply` 还要同步自定义 program 的
uniform 与 UBO，代价进一步放大。用户实测环境为 1.21.1 NeoForge + Iris 1.8.14 +
ComplementaryReimagined r5.5.1 + Sodium 0.8.13。

**修复**：`BakedRailRenderer` 重构为**按空间区域合并的共享静态 VBO**。

| 项目 | 上一版（每轨道独立 VBO） | 本版（区域共享 VBO） |
|---|---|---|
| 绘制与状态切换次数/帧 | O(可见轨道数 × 桶数) | O(可见区域数 × 桶数)，与原版共享缓冲路径同阶 |
| 几何、三角函数、逐段光照 | 只算一次 | 只算一次（不变） |
| 稳态 CPU 顶点重放 | 无 | 无（不变） |
| 顶点坐标基准 | 轨道包围盒角点 | 512 格区域锚点，绘制时施加「锚点 − 相机偏移」平移 |

顶点以相对区域锚点的坐标存储，避免把世界绝对坐标写进 float 顶点引起的远距离精度
抖动；长轨道可跨多个锚点区域，其顶点仍相对所属锚点，绘制变换保证位置精确。区域
大小取 512 格，在常见视距下可见区域数为个位数。

## 二、烘焙一致性与帧预算修复

- 每个区域批次精确记录 VBO 中实际包含的轨道集合；一条轨道只有在**所有**桶都已进入
  就绪批次时才交给烘焙路径，否则整条走动态路径，避免新增轨道入屏时的半绘制/双绘制。
- 光照重采样、轨道编辑只把批次标记为脏，旧 VBO 继续绘制，直到新 VBO 构建完成并
  原子发布后才关闭旧缓冲：无闪烁、无缺画，光照更新允许延迟数帧。
- 顶点总量超上限或重烘焙失败时按 120 帧 / 4 秒退避。此前超上限的新轨道每帧都会
  完整重走几何、重新录制并丢弃，重烘焙失败则每帧重试完整 walk，二者都是周期性
  帧时间尖峰。
- 首次烘焙、脏批次重建与光照重采样共用每帧 2 ms 预算，单帧最多重建 8 个批次；
  未就绪的轨道暂时由动态路径补齐，不产生入屏顿挫。
- 重烘焙的顶点计数改为「减去旧值再加新值」，修复重复累加造成的上限误判；堆内
  记录与 GPU 缓冲双份顶点总量上限由 400 万收紧到 200 万（约 150 MB）。

## 三、Radiance 捕获路径的逐段光照

Radiance 下 `NewOptimizedModel` 不创建 GL 缓冲，改为捕获 `RenderType.draw(MeshData)`
并每帧重放顶点。原 `CapturedVertexConsumer#setUv2` 会把顶点流里的 lightmap 统一
覆写为「每实例光照」，使烘焙轨道的逐段明暗被压平。烘焙模型现带 `bakedLight` 标记，
重放时转发已烘焙的逐段 lightmap；普通逐实例模型行为不变，共享适配器在 `finally`
中复位标记以免污染后续绘制。

## 四、原生 C++ 构建配置

`native/CMakeLists.txt` 把 C++17 保留为最低要求（CI 覆盖 Android NDK clang、
AppleClang、MSVC 等异构工具链），并按编译器能力自动探测可接受的更高标准：
`-std=c++26` / `-std=c++2c` / `-std=c++23` / `-std=c++2b` / `-std=c++20`
（MSVC 为 `/std:c++23` / `/std:c++20`），旧工具链自动回退，不破坏七平台构建。
同时通过 `check_ipo_supported` 在支持时开启 Release 的 LTO/IPO，并提供
`WRVK_ENABLE_LTO` 开关。

需要明确：语言标准档位本身不改变机器码质量，代码生成层面可量化的收益来自
Release 优化与 IPO（后者至少减小产物体积）；选取最高档是为了让解析/网格热路径
可使用 `constexpr` 数学、`std::span` / `string_view` 与新版标准库实现，并非宣称
标准号带来帧率提升。

本机 GCC 15.3.0 实测（`wrobj_tests` 各运行 30 次）：`-O3 -flto` 下 `-std=c++17`
平均 18.6 ms、`-std=c++26` 平均 18.5 ms；同为 C++26 时关闭 IPO 平均 18.3 ms、
开启 IPO 18.4 ms——两组差异均在测量噪声内，C++26 不劣于 C++17，因此选择编译器
支持的最高档不会牺牲执行性能；开启 IPO 后可执行文件由 429,564 字节降至
395,706 字节（−7.9%）。该微基准仅覆盖原生解析/网格用例，不代表游戏帧率。

## 五、TSC（`tsc-1.21.x`）审查与 pinned ref

审查覆盖模拟步隔离、保存文件原子替换、乘客生命周期与路径数值工具。发现并修复
`Utilities#circularClamp` 的两类边界问题：`double` 版本只校验 `value` 与 `min`
有限，`totalDegrees` 为 NaN、`max` 为无穷或计算结果为非有限值时会把 NaN 传播进
轨道倾角/时序计算；`long` 版本的 `totalDegrees * ceilDiv(...)` 与 `min - result`
在极值下可静默溢出并把结果钉到窗口边界。现补齐全部输入有限性检查、以
`Math.addExact/subtractExact/multiplyExact` 保护整数路径并在溢出时安全回退，新增
单元测试覆盖 NaN/Infinity、整数溢出与正常环绕。两个构建工作流钉住的 TSC 提交由
`8713f624dbe2a2708d841ba3e902dcf4e72e5eb5` 同步更新为
`f216f168c4d42005f45384c45526f78f91ec545b`。

## 六、验证与限制

- 本地：Java 语法校验、Stonecutter 1.21.1 / 1.21.4 双目标预处理校验、TSC 的
  Gradle 单元测试、原生 CMake 配置与编译（GCC 15.3.0、自动选定 C++26、LTO）
  及 `wrobj` ctest；C++17 / C++26 产物运行耗时对比见 §四。Windows 本机 Rust
  默认目标为 MSVC ABI，与 MinGW 链接用例不兼容，`wrvk` 链接与 Rust 传输测试
  交由 CI 的 Windows / Linux 作业完成。
- GitHub Actions：四目标模组构建、七平台原生库、发布来源校验。
- **性能结论限定**：本版全部性能结论均为渲染代码路径与调用次数推断，未进行实机
  帧时间基准测试；不以「实测提升 X%」表述。
- macOS arm64 库仍由 Intel runner 交叉编译，该平台的 ctest 不在 CI 运行（与
  yanyang.21 一致）；其余平台执行完整 ctest 与 Rust 传输测试。
- 发布附件的具体来源、构建 run、提交 SHA 与 SHA-256 以 release 随附的构建来源清单
  及校验和为准。
