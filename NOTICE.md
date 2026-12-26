# 许可与第三方组件

本项目的 Android 应用内嵌 [Mihomo](https://github.com/MetaCubeX/mihomo)（分支自 Clash.Meta）内核，
以 `gomobile bind` 静态链接进 `app/libs/bridge.aar` 并打包进 APK 分发。

- Mihomo 以 **GNU GPL v3** 授权（见其 [LICENSE](https://github.com/MetaCubeX/mihomo/blob/v1.19.36/LICENSE)）。
  本仓库即组合作品对应的完整源码与构建材料（`bridge/go/` + `app/` + [BUILD.md](BUILD.md)），
  任一 Release 标签均可复现对应 APK。
- 因此本项目整体按 **GPL v3** 授权（见 [LICENSE](LICENSE)）。闭源分发不可行，请先评估。

其他直接依赖（构建时自动获取）：Jetpack Compose / AndroidX（Apache-2.0）、
Kotlin 标准库（Apache-2.0）、`gopkg.in/yaml.v3`（Apache-2.0）。
