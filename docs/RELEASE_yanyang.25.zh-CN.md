# MTR-Yanyang 4.1.0-beta-2.yanyang.25

适用组合：Minecraft 1.21.1 / 1.21.4，Fabric / NeoForge。

本版是 yanyang.24 之后的渲染文字与出站口标识修复、纯 OpenGL 渲染开销优化，以及一轮全仓使用体验审查的修复汇总。完整逐条清单见 `CHANGELOG.md`。

## 一、站名牌 / 指示牌 / PIDS 文字显示修复

- **多行动态文字错位与重叠**：`DynamicTextureCache#getTextPixels` 在 yanyang.24 改为逐行等比缩放后，每行仍使用未缩放的 `textOffset` 再乘当前行 `scale`，不同宽度行（例如短中文 + 长英文站名）会挤到同一高度。现先求各行实际缩放比例并累计缩放后的行高，在可用高度内垂直居中后逐行绘制；未触发收缩时与原布局逐像素一致。
- **点阵滚动显示屏笔画空洞与空白**：`RouteMapGenerator#downsample` 将 2×2 全亮样本累加进 `byte`（4 × 64 = 256 回绕为 0），笔画内部出现空洞；现用 `int` 累加、四舍五入并夹取 255，边缘块按实际样本数平均。`generatePixelatedText` 在 `fullPixel=true` 且宽度为 `Integer.MAX_VALUE` 时 `* 2` 溢出为负，整屏空白；现饱和到 `Integer.MAX_VALUE`。字体未就绪时不再构造 0 尺寸 `NativeImage`。
- **动态贴图字体加载退避**：四个捆绑字体全部读取失败后 5 秒内不再为每个贴图请求重试全部字体，避免刷日志与占满生成线程；资源重载立即解除退避。

## 二、指示牌出站口标识修复

- **子出口名归一化副本**：`SignResource#getStationExits` 的子出口条目现在也创建归一化副本（不再把车站实时 `StationExit` 对象放进 1 秒缓存），带首尾空白 / 全角字符的出口名不会再被拆成空白或过宽标识。
- **出口贴片内边距随缩放**：同一牌位放多个出口或辅助文字挤占宽度时，`SpecialSignRouteStationExitRendererBase` 按 `scale` 压缩出口贴片宽度，但传给 `renderText` 的内边距未缩放，导致 `width - 2 * padding` 为负、`renderText` 算出负横向缩放而字母重叠或跑出贴片。现内边距按同一 `scale` 缩放，并在无正宽度 / 高度时拒绝绘制。

## 三、纯 OpenGL 渲染开销与稳定性

- **光照变体构建预算**：`NewOptimizedModel` 的光照变体在每帧最多 16 个之外新增 1 ms 构建时间预算，避免同一帧连续重放并上传多个大模型造成帧时间尖峰。
- **变体缓冲切换只绑 VAO**：同一 `(模型, 阶段)` 组内切换基础 / 光照变体时改用 `bindVariant`，不再重复 `setDefaultUniforms` / `apply`。
- **烘焙失效清理**：`BakedRailRenderer#invalidate` 清空上一帧的 `READY_BATCHES` 引用。

## 四、其他使用体验修复

- **遮雨罩**：`VehicleWeatherCover` 跳过转向架位置尚未解析的车厢（此前 `PositionAndRotation` 退化为原点，会在世界原点生成虚假遮雨罩）；单节异常载具不再中断其余载具的遮雨罩更新，告警按 5 秒节流。
- **上车检测**：`RenderVehicles` 将司机钥匙检测从每节车厢每帧提前到每列车每帧，避免对全部车厢重复读取手持物品。

## 五、验证与限制

- 本地：修改文件的 Java 语法校验（java-parser）与 Stonecutter 1.21.1 / 1.21.4 双目标预处理校验通过；从已发布 jar 提取贴图逐像素验证了 APG 门贴图透明区域（上一版修复依据）。
- GitHub Actions：`Build 1.21.x`（四目标构建与单测）、`Native Vulkan OBJ pipeline`（七平台原生库 + 四目标打包）、`Release verification checks` 全部 success。
- **未在游戏内实测**：站名牌与指示牌排版、点阵屏、出站口字母及渲染开销结论均基于代码路径与布局计算，需在实机（尤其 Sodium + Iris）中确认。
- 发布附件的来源、构建 run、提交 SHA 与 SHA-256 以 release 随附的构建来源清单及校验和为准。
