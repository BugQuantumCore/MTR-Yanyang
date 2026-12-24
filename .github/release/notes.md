# MTR-Yanyang 4.1.0-beta-2.yanyang.28

- 手动驾驶修复：登车时立即发送初始骑乘包（修正永远不会成立的 `ridingVehicleId == 0` 条件），首次包即带正确 `isDriver`，一秒一次状态重同步，线程化模拟等待 1000 ms。
- 无权限驾驶不再静默：钥匙不匹配/过期、钥匙无驾驶权限、车辆未启用手动驾驶时显示操作栏提示。
- 20 秒卡顿/GC：`CustomResourceLoader.RESOURCE_CACHE` 改为 8M 字符/2048 条目的有界 LRU，重载清空；`PacketRequestData` 轮询 500 ms → 2000 ms；分包待重组/缓冲上限适度收紧。
- 其他：异常节点扫描每 20 帧重扫；复核确认 H2 地图瓦片已是增量生成、TSC S11 已逐车隔离、R10 为已知保留项。

详见 `CHANGELOG.md` 与 `docs/RELEASE_yanyang.28.zh-CN.md`。
