# Clash Stream Bench 项目规范

## 所有界面统一遵循 Apple Design Skill

适用于整个仓库内的界面设计、原型、开发、重构和评审。新页面、局部改动、图标、图表、文案、加载与异常状态均在范围内。

1. 开始界面工作前，阅读 [DESIGN.md](DESIGN.md) 和 `.design-rules/SKILL.md`。后者来自 [dickwu/apple-design-skill](https://github.com/dickwu/apple-design-skill)，版本由 Git 子模块固定。缺少本地文件时，在仓库根目录执行 `git submodule update --init -- .design-rules`。
2. 按技能的 `Always load` 阅读 `.design-rules/references/cross-platform.md` 和 `.design-rules/references/hig/` 下的 `accessibility.md`、`layout.md`、`typography.md`、`color.md`、`designing-for-ios.md`。再根据涉及的组件按 `Load by what is on screen` 选读相关章节。离线且子模块不可用时先依据本地规范工作，说明未核对的部分。
3. 应用技能中面向 Android 的原则和基础规范。用 Kotlin 与 Jetpack Compose 实现统一主题及可复用组件。保留系统返回、输入、权限、字体缩放和 TalkBack 行为。产品特有的尺寸、色值和布局遵循 [DESIGN.md](DESIGN.md)。
4. 交付前按设计规范末尾的清单核对受影响流程。评审发现要写明具体问题、影响、依据的文件和章节、可执行的 Compose 修改。优先修复无障碍与关键操作问题，区分实测结果和待验证项。

设计子模块只供查阅，不打包进 APK。更新时检查上游差异，同步维护本项目规范。
