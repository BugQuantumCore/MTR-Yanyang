# MTR-Yanyang 4.1.0-beta-2.yanyang.24

修复列车 / 轨道 / 电梯模型在夜晚户外高亮（改为真实方块 / 天空光：所有渲染路径拿到打包光照，纯 OpenGL 按光照值缓存静态缓冲变体，原生管线按 `max(block, sky − skyDarken)` 变暗）；站名牌 / PIDS 乱码与中文缺失（捆绑简体字体链、跳过逻辑字体回退、等比缩放、点阵屏 2× 超采样）；指示牌出站口标识重叠与中文缺失（出口名 trim / NFKC、同名子出口去重、聚合出口优先取双语目的地、长名哈希 id）。

全仓审查另修复约二十项：NeoForge 1.21.4 贴图集改名导致的自定义资源从不加载、碰撞箱包围盒镜像、红石双面信号机、Beryl 切换后 OBJ 模型消失与骑乘被踢下、轨道烘焙淘汰与批次清理、预览载具模型泄漏等。

原生 C++ / Rust 构建全线 `-O3`（MSVC `/O2`）+ LTO + 底层分配优化；Rust `opt-level 3` / fat LTO / `codegen-units 1`，FFI 入口 panic 与异常边界加固。详见 `CHANGELOG.md` 与 `docs/RELEASE_yanyang.24.zh-CN.md`。

macOS arm64 交叉编译平台的 ctest 不在 CI 运行。发布附件的来源、构建 run、提交 SHA 与 SHA-256 以随附的构建来源清单及校验和为准。
