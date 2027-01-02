<p align="center">
  <img src="docs/assets/readme-hero.jpg" alt="Today — 每日待办 · 应用使用 · 电量曲线（无 Root / ADB & Shizuku / Root 功能范围韦恩图）" width="100%" />
</p>

# Today

> 极简、纯本地离线、极致省内存的 Android「每日待办 + 应用使用统计 + 充放电曲线」三合一工具。  
> Minimalist, 100% offline, ultra-low-memory Android daily Todo, app usage insights, and battery charge/discharge curve companion.

---

## 核心特性 / Highlights

- **物理级零联网隐私**：`AndroidManifest.xml` **不包含 `INTERNET` 权限**，数据完全留在本机 SQLite，支持一键备份/恢复 `.db` 与导出 `.json` / `.csv`。
- **克制、零冗余的杂志风三页界面**：单行日期头 + 顶部三段胶囊（**待办 / 用机 / 电量**）；遵循「少即更好」与渐进披露原则，去除所有重复标题与无关噪声——待办采用圆形勾选、滑动撤销删除与底部无框胶囊速记；用机主卡直出总时长、较昨日对比、解锁/高峰轻语与 24h 柱图（点击应用行展开流量/耗电/时段详情）；电量主卡直出电量、功率、带 20% 刻度电量条与自校准 ETA 面板（点击查看电压/估算容量/亮息屏画像，滑动曲线动态查点）。
- **状态栏静默待办看板（0 MB 后台常驻）**：可选在状态栏与下拉通知栏实时显示今日待办列表（最多 6 条），支持在通知栏直接点击「完成」或「添加」，采用标准静默通知模板，无前台 Service 常驻内存，兼容 HyperOS 与 Android 10–15。
- **零冗余全宽极简桌面小部件（0 MB 后台常驻）**：不重复展示系统时钟日期与无意义 `0/1`，90% 空间留给清晰全宽待办清单 + 顶部圆形 `＋`，底部无框单条留白承载 24h 微柱图/用机时长与矢量电量/实时充放推测，Android 12+ 自动跟随壁纸莫奈变色。
- **每次必录的充放电曲线**：支持 **今日走势** 与 **每次充放电** 双视角切换，绘制 `0–100%` 电量曲线、充电/亮屏/息屏状态底色，以及（Root/支持机型）功率 `W`、电流 `mA`、温度 `℃` 叠加曲线。
- **极致省内存三档无感分级**：
  - **标准模式 · 无 Root（0 MB 后台常驻）**：`UsageStatsManager` + `NetworkStatsManager` + 插拔充电系统广播 + 15 分钟低频原生 `JobScheduler`（零 WorkManager/Room 冗余），无常驻通知栏。
  - **增强模式 · ADB / Shizuku（0 MB 后台常驻）**：短生命周期 Shizuku `UserService` 按需读取系统电量历史，精确补全每 1% 电量变化、亮息屏分段与应用耗电归因 / 唤醒统计。
  - **完整模式 · Root（~1 MB 纯 Rust 原生守护进程 `todayd`）**：零 Tokio / 零 SQLite 的静态 Rust 二进制，通过 Linux 内核 `AF_NETLINK` (`NETLINK_KOBJECT_UEVENT`) 零轮询监听 `power_supply` 事件，空闲 0.00% CPU，免疫国产 ROM 杀后台，无常驻通知栏。
- **极简每日待办 + 桌面小组件**：新增、勾选（记录完成时间）、编辑、长按拖拽排序、未完成次日自动顺延；原生 `RemoteViews` 桌面小组件不占本 App 常驻内存。
- **莫奈自动变色 + AMOLED 纯黑模式**：Android 12+ 默认支持 Material You 莫奈动态取色（应用界面与桌面小部件均随壁纸柔和变色，设置页可一键切换），自动跟随系统深浅色并支持纯黑 `#000000` 主题；原生 Android Views + 自绘硬件加速 `Canvas` 图表，无 Flutter / Compose / 第三方图表库负担。
- **内置自校准充放电时间推测**：纯本地学习每 10% 电量区间的充电 CC-CV 降速曲线、亮屏/息屏耗电画像与电池有效容量，实时推测 **充至 100%** 与 **降至 20%** 所需时间与预计时刻，并在每次实际充放电后闭环回验、自动修正偏差；今日电量曲线同步绘制虚线预测尾段。

---

## 文档备份 / Documentation

- [需求决策记录（Requirements & Grill-me Backup）](docs/REQUIREMENTS.md)
- [架构规格书与开源调研综合方案（SPEC v1.0）](docs/SPEC.md)

---

## 项目结构 / Repository Layout

```text
├── todayd/                    # 纯 Rust 超低内存 Root 原生守护进程（~250KB / ~1MB RSS）
├── app/                       # 纯 Kotlin 原生 Views + Canvas + SQLite Android 客户端（Android 10+）
├── docs/                      # 需求决策记录、技术架构 SPEC 与 README 视觉资源
└── .github/workflows/         # GitHub Actions 全自动云端编译（Rust NDK 交叉编译 + Android APK）
```

---

## 获取安装包 / Download & Build

- **直接下载（推荐）**：打开本仓库 **[Releases](https://github.com/F10w-0x00/Today/releases)** 页面，直接下载最新版本的 `Today-v*.apk` 安装即可。
- **开发构建**：每次推送代码后，GitHub Actions 也会自动交叉编译 `todayd`（`arm64-v8a` / `armeabi-v7a`）并在 **Actions** 页面的 Artifacts 中提供最新构建包。
- 手机安装后，按需在应用内 **设置** 页面开启：
  - **必选**：应用使用权限（统计每日应用使用时长）
  - **可选增强（免 Root）**：连接 Shizuku，或通过电脑一次性执行授权命令获取更细电量历史
  - **可选完整模式（Root）**：授予 Root 权限并一键开启高精度后台（支持开机自动开启）

---

## License

MIT
