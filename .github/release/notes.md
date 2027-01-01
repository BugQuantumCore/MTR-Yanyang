# MTR-Yanyang 4.1.0-beta-2.yanyang.31

- 根因：Beryl 光照兼容层把打包光照的 block/sky nibble 顺序写反。`LightTexture.pack(block, sky)` 实际为 `block << 4 | sky << 20`（block 在 bits 4-7，sky 在 bits 20-23），但 `VulkanCompat` 把 bits 20-23 当 block、bits 4-7 当 sky：
  - `capBlockLightForBeryl(0xF000F0)` 输出 `pack(15, 4)` 而非 `pack(4, 15)`，block 仍为 15 导致 1.76× 暖色过曝，sky 被压到 4 导致环境/太阳/阴影失效；
  - `staticModelBakedLight` 为 EXTERIOR 模型烘焙 `pack(15, 4)`，列车外壳、车门、标牌等静态模型在 VulkanMod+Beryl 下持续偏色发亮；
  - `overlayLightForBeryl` 把两个上限用反，输出 `pack(11, 8)` 而非 `pack(8, 11)`。
- 修复：新增 `BerylLight` 统一实现与 `LightTexture.pack/block/sky` 位级一致的打包、仅截断 block、分别截断 block/sky 与 `pack(4, 15)` EXTERIOR 烘焙；`VulkanCompat` 三个接口全部委托它；`MainRenderer.renderModel` 在入口统一把 legacy raw 0-15 亮度归一化为 packed（幂等）并改为先转换再截断；`BakedRailRenderer` 同步修正。
- 验证：新增 JUnit `BerylLightTest`，穷举 256 组 block/sky 对照原版 `LightTexture` 校验全部通过；本地直接位级校验 `staticExteriorLight`/`cap(FULL_BRIGHT)` 为 `0x0F000040`（旧实现 `0x004000F0`）；CI 四目标构建并运行单元测试。

详见 `CHANGELOG.md` 与 `docs/RELEASE_yanyang.31.zh-CN.md`。
