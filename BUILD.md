# 构建说明

本仓库按 [README.md](README.md) 的设计实现了可安装的 Android APK。

## 一键构建

```bash
./scripts/build-apk.sh
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（仅 `arm64-v8a`）。

使用 Go 1.26 或更高版本、`gomobile`、`gobind`、JDK 17、Android SDK（platform-34、build-tools 34）与 NDK 26.1.10909125。可用 `JAVA_HOME`、`ANDROID_HOME` 和 `ANDROID_NDK_HOME` 覆盖脚本中的 macOS 默认路径。

```bash
mobile=$(cd bridge/go && go list -m -f '{{.Version}}' golang.org/x/mobile)
go install "golang.org/x/mobile/cmd/gomobile@$mobile"
go install "golang.org/x/mobile/cmd/gobind@$mobile"
export PATH="$(go env GOPATH)/bin:$PATH"
gomobile init
```

## 结构

| 目录 | 内容 |
| --- | --- |
| `bridge/go/` | Go 桥接层：mihomo v1.19.36 解析 Clash YAML proxies、按节点拨号、HTTPS 延迟 / 单连接下载 / HLS 逐片测量。`go test ./...` 含导入白名单与地址校验测试 |
| `app/src/main/java/com/csbench/app/` | Kotlin + Compose：导入、选择、进度、结果、详情、设置；调度器与缓冲模拟在 `bench/` |
| `app/src/test/` | 回放 README 两组时间序列，验证 0 秒与 3 秒卡顿，并检查预算、候选阶段、中位数、样本有效性与分块解码 |

gomobile 生成 API：`bridge.Session#import_ / runLatency / runDownload / runHls / cancel`，
进度轮询 `bridge.Progress`。构建 AAR：见 `scripts/build-apk.sh` 第 2 步。

## 与设计文档的对应

- 只解析 proxies、协议白名单（vless/vmess/trojan/ss/http/socks5）、拒绝内网/回环目标：`bridge.go` 的 `Import`/`validateServer`
- 每节点独立适配器 + 独立 Transport、HTTP/1.1、禁环境代理与跳转、失败不回退直连：`Session.transport`
- 延迟双源各 2 次或单源 3 次，最多 4 节点并行。快测每源 2 秒 / 4 MB、持续每源 1+8 秒、视频 80 MB / 30 秒样片：`BenchViewModel`
- 预算谁先到谁停、订阅单列、退后台取消并暂停、VPN/计费默认暂停：同上
- 缓冲模拟伪代码逐行对应：`BufferSim.kt`（纯函数 + 单测）
- 界面遵循 [DESIGN.md](DESIGN.md)：语义色、32/22/17/14 sp 字级、4 dp 栅格、16 dp 圆角分组、每秒速率图无平滑插值且共用刻度、宽窗口列表+详情并排

## 验证与发布

脚本会创建 `app/libs` 并执行 Go 检查和 Android 调试版单元测试。可另行运行以下检查。

```bash
(cd bridge/go && go test -race ./...)
./gradlew testReleaseUnitTest lintRelease
```

正式发布前配置本地 `keystore.properties`，字段为 `storeFile`（相对 app 目录）、`storePassword`、`keyAlias` 和 `keyPassword`。签名文件和密码不得入库。使用 `./gradlew assembleRelease` 构建，通过 `apksigner verify --print-certs` 核对证书与上一发布版一致，再测试覆盖安装。

## 更新与报告

- 正式包开启 R8、资源裁剪和 JNI 库压缩。保留 `bridge.**`、`go.**` 的 JNI 入口。覆盖安装需递增 versionCode，并继续使用同一签名。
- 更新器读取固定仓库的 latest 正式版。Git 标签使用 `vX.Y.Z`，APK 按 `clash-stream-bench-vX.Y.Z.apk` 命名，必须有 GitHub 提供的 SHA-256 digest，文件大小不超过 100 MB。上传后核对文件和摘要再发布。调试签名无法覆盖正式版。
- `report/Report.kt` 使用 Canvas 逐行绘制，`report/PngRows.kt` 生成 RGB PNG 数据流。导出调用系统文档选择器，无需申请共享存储读写权限。A、B 合并规则在 `bench/Comparison.kt`。

## 已知边界

- 仅 Clash YAML 订阅；Base64 链接列表会提示格式（按 README 首版约定）
- 延迟默认用 Cloudflare 和 Google，下载默认用 OVH 和 Hetzner，视频用 Apple 公开 HLS 示例，可在设置中替换为自有获准源
- 分发注意：内嵌 mihomo（GPLv3），对外发布前需核对许可与源码提供方式
