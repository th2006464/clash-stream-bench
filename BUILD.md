# 构建说明

本仓库按 [README.md](README.md) 的设计实现了一个可安装的原型 APK（v0.1.0）。

## 一键构建

```bash
./scripts/build-apk.sh
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（仅 `arm64-v8a`，见 README「先做 arm64 真机验证」）。

依赖：Go 1.23+、`gomobile`、JDK 17、Android SDK（platform-34、build-tools 34）与 NDK 26.x。

```bash
brew install go
go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init
```

## 结构

| 目录 | 内容 |
| --- | --- |
| `bridge/go/` | Go 桥接层：mihomo v1.19.36 解析 Clash YAML proxies、按节点拨号、HTTPS 延迟 / 单连接下载 / HLS 逐片测量。`go test ./...` 含导入白名单与地址校验测试 |
| `app/src/main/java/com/csbench/app/` | Kotlin + Compose：导入、选择、进度、结果、详情、设置；调度器与缓冲模拟在 `bench/` |
| `app/src/test/` | `BufferSimTest`：回放 README 两组时间序列，验收 0 秒与 3 秒卡顿 |

gomobile 生成 API：`bridge.Session#import_ / runLatency / runDownload / runHls / cancel`，
进度轮询 `bridge.Progress`。构建 AAR：见 `scripts/build-apk.sh` 第 2 步。

## 与设计文档的对应

- 只解析 proxies、协议白名单（vless/vmess/trojan/ss/http/socks5）、拒绝内网/回环目标：`bridge.go` 的 `Import`/`validateServer`
- 每节点独立适配器 + 独立 Transport、HTTP/1.1、禁环境代理与跳转、失败不回退直连：`Session.transport`
- 延迟 3 次新连接 / 最多 4 节点并行、快测 2 秒 / 4 MB、持续 1+8 秒、视频 80 MB / 30 秒样片：`BenchViewModel`
- 预算谁先到谁停、订阅单列、退后台取消并暂停、VPN/计费默认暂停：同上
- 缓冲模拟伪代码逐行对应：`BufferSim.kt`（纯函数 + 单测）
- 界面遵循 [DESIGN.md](DESIGN.md)：语义色、32/22/17/14 sp 字级、4 dp 栅格、16 dp 圆角分组、每秒速率图无平滑插值且共用刻度、宽窗口列表+详情并排

## 已知边界（v0.1.0）

- 仅 Clash YAML 订阅；Base64 链接列表会提示格式（按 README 首版约定）
- 默认测试源为 Cloudflare 公共测速端点与 Apple 公开 HLS 示例，可在设置中替换为自有获准源
- 分发注意：内嵌 mihomo（GPLv3），对外发布前需核对许可与源码提供方式
