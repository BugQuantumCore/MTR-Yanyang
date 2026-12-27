# MTR-Yanyang 4.1.0-beta-2.yanyang.29

- 资源包创建器：修复 `/creator/` 页面空白（base-href `/creator/` + API 根路径 `/mtr/api/creator/`），缺失资源返回 404，前缀只剥离一次；新增创建器网站嵌入校验；上传 zip 校验/转换在重置前完成并返回可读错误 JSON。
- 渲染与性能：以动态代理实现可选 Sodium `VertexBufferWriter`（移除日志性能提示，兼容 1.21.1/1.21.4 Sodium API，无编译/打包依赖）；地图瓦片 1.5 ms 时间预算与零分配采样；乘客在线皮肤默认关闭。
- TSC：轨道空间网格索引减少轨道×客户端扫描；立即部署改用信号/列车占位的车辆位置表；损坏存档初始化逐项容错。
- AI 乘客：客户端新增真实 `AiPassengerEntity extends RemotePlayer` 实体；服务端新增 Fabric/NeoForge `FakePlayer` 子类（真正的 `ServerPlayer` / `minecraft:player`）加入 `ServerLevel` 与玩家列表，对真实客户端不广播、不存档并自动清理，服务端模组可通过标准玩家/实体 API 识别访问。未引入 JNI。

详见 `CHANGELOG.md` 与 `docs/RELEASE_yanyang.29.zh-CN.md`。
