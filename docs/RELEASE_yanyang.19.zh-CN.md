# MTR-Yanyang 4.1.0-beta-2.yanyang.19

适用组合：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。

此版本包含 yanyang.18 之后的三项渲染修复：资源包缺失的风箱/挡板纹理不再显示紫黑棋盘格或在 VulkanMod 下崩溃渲染线程；单次计划绘制失败不再杀死整个游戏；一帧内重复排队的小网格合并为一次绘制调用。构建与测试全部在 GitHub Actions 执行，没有在本地构建、测试、运行游戏或进行性能基准。发布附件的具体来源、构建 run、提交 SHA 和 SHA-256 以 release 随附的构建来源清单及校验和为准。

## 主要修改

- **缺失风箱/挡板纹理的优雅降级（ModelProperties）**：model-properties JSON 中引用了、但任何资源包都没有提供的 gangway/barrier 面板纹理，现在在加载时即被移除引用——渲染效果与该可选字段未设置时完全一致（该面板不绘制），并按纹理只记录一次警告日志。此前在原生 OpenGL 下，每节车厢之间会显示 missingno 紫黑棋盘格（日志反复出现 `Failed to load texture: mtr:.../..._connector_*.png`）；在 VulkanMod 下，缺失纹理回退携带 `null VkGlTexture`，其绑定在 `RenderLayer#startDrawing` 内直接抛出异常并崩溃渲染线程（2026-11-21 崩溃报告）。运行时注册的动态纹理（`dynamic/...` 标识符，例如脚本创建的显示屏）没有 pack 文件属于正常设计，豁免该检查；资源管理器在重载中途不可用时保守保留引用，由下一条的渲染线程保护兜底。
- **每次绘制的渲染线程崩溃保护（MainRenderer）**：任一计划绘制抛出异常（纹理绑定损坏、动态纹理已释放、驱动错误）时，跳过该次绘制并按 `(identifier, layer)` 组合只记录一次日志，不再让异常杀死渲染线程和游戏；已记录失败键的集合有上限，损坏的资源包不能使其无限增长。
- **多实例网格合并绘制（MainRenderer / NewOptimizedModel(Group)）**：同一网格在一帧内排队多次（`>= 3` 实例且 `<= 4096` 顶点——重复的轨道段、每节车厢共享的部件、每车脚本模块）时，所有实例重放进该 `(layer, texture)` 桶的同一个共享计划缓冲，替代每实例一次 `setupRenderState + drawWithShader`。300 米侧线的自定义轨道模型此前意味着每帧数百次额外绘制调用，在 Iris + 光影包下足以明显拖慢帧率。GL 路径为此保留顶点发射器（组的存储数据存活期长于模型，仅闭包被固定）；light stage 到 queued-layer 的映射保持 VulkanMod beacon-beam 重定向（`lightStagesNeedNewEntity`）不变。

TSC 依赖保持固定提交 `601876836d8eb4fdf010c6a2ff969dda8ee19b72` 不变。

## 发布检查

发行流程要求来源是 `1.21.x` 上成功的完整原生 push 构建，并核对其源码 SHA。四个发行 JAR 必须包含与该运行原生产物逐字节一致的八份平台库及六个 shader；release tag 指向该构建的源码提交，而不是后续发布配置提交。

原生平台目录包括 Windows x64/ARM64、Linux x64/ARM64、macOS ARM64、Android ARM64、iOS ARM64 和 iPadOS ARM64。iPadOS 使用 iOS 库的副本，不是独立设备测试。普通 Java 构建产物不能替代已注入原生库的发行 JAR。

## 使用与验证边界

- 根据 Minecraft 版本和加载器选择对应的 JAR，替换旧版模组文件，避免同时保留多个 MTR-Yanyang 版本。
- 缺失纹理的判定基于客户端资源管理器在模型加载时的查询；`dynamic/` 前缀之外的运行时生成纹理（若有自定义集成）仍会照常进入渲染，由每绘制崩溃保护兜底而不是被静默移除。
- 合并绘制针对的是同一网格的重复实例；不同网格之间不做合并，几何、光照与渲染层次经由与直接绘制完全相同的管线（同一批 `QueuedRenderLayer` 映射），未在真实 GPU 上做帧时间基准，不承诺具体 FPS 数值。
- 未进行真实 GPU、Radiance/Beryl 游戏画面、帧时间或显存基准，不能据此承诺所有驱动/模组组合兼容。
- Android/iOS 为交叉编译；录制式 Vulkan 单元测试不是显卡驱动验证。
- yanyang.18 发布说明中列出的后续工作（GPU fence/frame-slot 所有权、原生失败后的完整模型回退、每顶点颜色、共享模型跨列车文字/门映射、部分资源生命周期等）在本版仍未完成。

详细覆盖与未完成项见 `docs/AUDIT_2026-11-14.zh-CN.md`、`docs/PERFORMANCE.md` 与 `docs/PENDING.md`。本说明没有将源码审查或 CI 成功等同于游戏实机验证。
