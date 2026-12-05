# MTR-Yanyang 4.1.0-beta-2.yanyang.22

修复纯 OpenGL（含 Sodium / Iris）下相对原版 4.1.0-beta-2 的帧率回归：轨道静态几何改为按区域合并的共享 VBO，绘制与状态切换次数回到原版同阶。

另含烘焙预算与一致性、Radiance 逐段光照、C++ 构建与 TSC 数值边界修复。详见 CHANGELOG.md。

macOS arm64 交叉编译平台的 ctest 不在 CI 运行。
