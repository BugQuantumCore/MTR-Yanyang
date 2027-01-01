# MTR-Yanyang 4.1.0-beta-2.yanyang.31

适用：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。完整说明见 `CHANGELOG.md`，摘要如下。

## 根因：Beryl 光照兼容层把 block/sky nibble 写反

- 原版 `LightTexture.pack(block, sky)` 为 `block << 4 | sky << 20`：block 光在 bits 4-7，sky 光在 bits 20-23；`LightTexture.block/sky` 与 Beryl `entity.vsh`（`UV2.x`=block 发光、`UV2.y`=sky 环境/太阳门控）均按此读取。
- 原实现的 `capBlockLightForBeryl`、`staticModelBakedLight`、`overlayLightForBeryl` 及注释全部把两者对调：
  - `capBlockLightForBeryl(0xF000F0)` 输出 `pack(15, 4)` 而非 `pack(4, 15)`：block 仍为 15（1.76× 暖色过曝），sky 被压到 4（环境/太阳/阴影失效）。
  - `staticModelBakedLight` 为 EXTERIOR 模型烘焙 `pack(15, 4)`，列车外壳等静态模型持续过曝发红且失去正常光照。
  - `overlayLightForBeryl` 输出 `pack(11, 8)` 而非 `pack(8, 11)`，轨道预览叠加层颜色/亮度错误。
  - `MainRenderer` 先截断后转换 raw 0-15 亮度，使 legacy 亮度输入绕过截断。

## 修改

- 新增 `BerylLight`：与 `LightTexture.pack/block/sky` 位级一致的打包/解包、仅截断 block、分别截断 block/sky、EXTERIOR 烘焙 `pack(4, 15)`。
- `VulkanCompat` 的 `capBlockLightForBeryl` / `overlayLightForBeryl` / `staticModelBakedLight` 全部委托 `BerylLight` 并修正掩码与文档。
- `MainRenderer.renderModel` 入口统一把 raw 0-15 亮度转换为 packed（幂等），captured/batched 路径改为先转换再截断；`BakedRailRenderer` 同步调整。
- 新增 `BerylLightTest`（JUnit），穷举 256 组 block/sky 对照原版 `LightTexture` 断言。

## 验证

- 本地用 1.21.1 命名映射客户端 jar 直接运行位级校验：256 组全部通过，`staticExteriorLight`/`cap(FULL_BRIGHT)` 均为 `0x0F000040`（旧实现 `0x004000F0`）。
- java-parser 语法校验与 Stonecutter 1.21.1/1.21.4 预处理校验通过；CI 四目标构建并运行单元测试、七平台原生构建与发布资产校验。
