# Clash Stream Bench 版本评估

评估基线为 [v0.1.0](https://github.com/th2006464/clash-stream-bench/tree/v0.1.0)。本次保留 Kotlin + Compose 与 Go + Mihomo 的分工，重写下载计时、分片完整性判断和任务调度。最重要的验收条件是预算到达时能停、停止后不会继续下载、缺失数据不会被排进优质节点。

## 会改变测速结论的问题

| 优先级 | 旧版行为与影响 | v0.1.1 的改动 |
| --- | --- | --- |
| 高 | [下载循环](https://github.com/th2006464/clash-stream-bench/blob/v0.1.0/bridge/go/bridge.go#L571-L608) 仅在读到数据后检查时间，且预热不受字节上限约束。局部测试设置 70,123 字节上限，实际读到 200,000 字节 | 限制每次读取长度，预热计入单项和整轮预算。首字节和测量窗口各有超时，读阻塞也会停止 |
| 高 | [视频循环](https://github.com/th2006464/clash-stream-bench/blob/v0.1.0/bridge/go/bridge.go#L875-L920) 收到 200 就可计为成功。截断的片段增加缓冲，逐片取整还会提前结束测试 | 两级清单及失败分片都计费。只累计完整片段的原始小数时长，完整样本达到 30 秒后才计算卡顿。清单、分片只允许同源 HTTPS |
| 高 | [任务调度](https://github.com/th2006464/clash-stream-bench/blob/v0.1.0/app/src/main/java/com/csbench/app/bench/BenchViewModel.kt#L243-L284) 对两种复测同时给出默认选择。切网、后台和重试时可能覆盖暂停状态或漏计数据 | 只执行勾选的阶段。所有阶段共用暂停控制，重试扣除已经消耗的字节，新一轮清空旧结果 |
| 中 | [样本统计](https://github.com/th2006464/clash-stream-bench/blob/v0.1.0/app/src/main/java/com/csbench/app/data/Models.kt#L24-L77) 把尾部不足一秒的窗口计入峰值，两个成功样本的中位数取较大者 | 只统计完整秒，保留停顿零值。持续样本不足 3 秒回退到明确标注的快测值。错误和已取消样本无均速 |

## 界面评审

### 总评

旧版需要改进。保留分组列表、共用刻度的速度图和实测与模拟分列的做法。首屏要能看出测了什么、还会用多少流量，以及怎样停止。

### 关键问题

- **候选操作不可达。** [原候选列表](https://github.com/th2006464/clash-stream-bench/blob/v0.1.0/app/src/main/java/com/csbench/app/ui/screens/RunScreen.kt#L165-L201) 在固定区一次铺开两组节点。小屏或大字号下操作可能被挤出。改用独立 `LazyColumn`，主操作和剩余预算放在列表顶部，运行中“停止测试”始终可见。依据为 `layout.md › Adaptability` 和 `progress-indicators.md › Best practices`。
- **详情页中断。** 在候选构建中复现延迟全部失败后打开详情闪退。重写空样本、异常样本、有效样本的 Compose 分支，单项均可补测。按 `accessibility.md › Mobility` 保留明确的返回和停止按钮。

### 交互与细节

- **高优先级。** [本地文件和返回逻辑](https://github.com/th2006464/clash-stream-bench/blob/v0.1.0/app/src/main/java/com/csbench/app/MainActivity.kt#L75-L126) 会在读取过程中重置触发键，设置页返回也可能离开结果。改为在 ViewModel 读取所选文件，系统返回与界面按钮使用同一路径。
- **中优先级。** 按 `typography.md › Supporting Dynamic Type` 允许读数分行、按钮增高，采用完整的复选框行触控区域。支持系统深色模式。指南章节对应 [Apple Design Skill](https://github.com/dickwu/apple-design-skill/tree/1a49b2289d23e34be196334786c8d176827586a5/references/hig)。

## 验证范围

- [Go 回归测试](bridge/go/measurement_test.go) 使用本地 HTTPS 测试服务器，覆盖正常下载、阻塞、短响应、预算、主清单选档、分片错误及取消恢复。另运行竞态检测。
- [Android 单元测试](app/src/test/java/com/csbench/app/bench) 验证缓冲模拟、窗口、中位数、勾选模式、预算和 UTF-8 分块。旧版新增的四个统计用例全部失败，修复后通过。
- 在隔离的 Android 15 arm64 模拟器上检查覆盖安装、合成 YAML 文件导入、失败结果、节点详情、设置返回、计费网络确认、深色和 1.8 倍字号。另用临时测试包注入模拟测量值，检查 9 条候选仅开启视频时的选择和视频排序。模拟数据未写入发布版。
- 尚未用真实订阅验证不同运营商、协议组合、实际出口和长时间连续测速。未完整验收 TalkBack、所有窗口尺寸及最高字号。Android Lint 有依赖版本等警告，部分 Compose 规则与当前工具链不兼容而跳过。

## 下一步建议

1. **优先验证出口与限速。** 用两条已知不同出口的授权线路交替执行 A、B、A。受控源站设 8 和 40 Mbps 两档，在排除接入带宽瓶颈后，检查稳定段是否分别接近 1 和 5 MB/s。断开代理后必须失败。将机型、网络和时间写入测试记录。
2. **固定可比条件。** 为样片增加版本和实际码率标识，把不同源、不同变体和切网后的数据分组。大批量订阅增加搜索和批量勾选。公开示例源可能改变档位和可用性。
3. **补齐输入和发布验证。** 对订阅地址、节点域名的解析及实际连接统一执行公网限制，补齐嵌套字段和重定向测试。升级并匹配 Compose、Lint 和 Android 构建工具版本，加入自动化安装回归和多机型测试。
