# Today

> 极简、纯本地离线、极致省内存的 Android「App 使用统计 + 每次充放电曲线 + 每日 Todo」三合一工具。  
> Minimalist, 100% offline, ultra-low-memory Android app usage tracker, charge/discharge curve logger, and daily Todo dashboard.

---

## 核心特性 / Highlights

- **物理级零联网隐私**：`AndroidManifest.xml` **不包含 `INTERNET` 权限**，数据完全留在本机 SQLite，支持一键导出/恢复 `.db` / `.json` / `.csv`。
- **按日期统一联动主页**：顶部切换任意日期，上半区同步查看当天 App 使用统计、24h 分布、Top App 排行与充放电曲线，下半区管理当天 Todo。
- **每次必录的充放电曲线**：支持 **按天 24h** 与 **每次充放电循环** 双视角切换，绘制 `0–100%` 电量曲线、充电/亮屏/息屏状态色带，以及（Root/支持机型）功率 `W`、电流 `mA`、电压 `mV`、温度 `℃` 叠加曲线。
- **极致省内存三档无感分级**：
  - **Tier 1 标准无 Root（0 MB 后台常驻）**：`UsageStatsManager` + `NetworkStatsManager` + 插拔充电系统广播 + 15 分钟低频原生 `JobScheduler`（零 WorkManager/Room 冗余），无常驻通知栏。
  - **Tier 2 Shizuku / ADB 授权（0 MB 后台常驻）**：短生命周期 Shizuku `UserService` 按需解析 `dumpsys batterystats`，精确补全每 1% 电量变化、亮息屏与每 App 唤醒/估算耗电 `mAh`。
  - **Tier 3 Root 模式（~1 MB 纯 Rust 原生守护进程 `trackerd`）**：零 Tokio / 零 SQLite 的静态 Rust 二进制，通过 Linux 内核 `AF_NETLINK` (`NETLINK_KOBJECT_UEVENT`) 零轮询监听 `power_supply` 事件，空闲 0.00% CPU，免疫国产 ROM 杀后台，无常驻通知栏。
- **极简每日 Todo + 桌面小组件**：新增、勾选（自动记录完成时间戳）、编辑、长按拖拽排序、未完成跨天自动顺延；原生 `RemoteViews` 桌面小组件不占本 App 常驻内存。
- **Material 3 + AMOLED 纯黑模式**：自动跟随系统深浅色，支持纯黑 `#000000` 主题；原生 Android Views + 自绘硬件加速 `Canvas` 图表，无 Flutter / Compose / 第三方图表库负担。

---

## 文档备份 / Documentation

- [需求决策记录（Requirements & Grill-me Backup）](docs/REQUIREMENTS.md)
- [架构规格书与开源调研综合方案（SPEC v1.0）](docs/SPEC.md)

---

## 项目结构 / Repository Layout

```text
├── trackerd/                  # 纯 Rust 超低内存 Root 原生守护进程（~250KB / ~1MB RSS）
├── app/                       # 纯 Kotlin 原生 Views + Canvas + SQLite Android 客户端（Android 10+）
├── docs/                      # 需求决策记录与技术架构 SPEC
└── .github/workflows/         # GitHub Actions 全自动云端编译（Rust NDK 交叉编译 + Android APK）
```

---

## 获取安装包 / Download & Build

每次推送代码后，GitHub Actions 会自动交叉编译 `trackerd`（`arm64-v8a` / `armeabi-v7a`）并打包进 Android APK：
1. 打开本仓库 **Actions** 页面 → 选择最新的绿色构建 → 下载 Artifacts 中的 `today-debug-apk` 或 `today-release-unsigned-apk`。
2. 手机安装后，按需在应用内 **设置** 页面开启：
   - **必选**：使用情况访问权（`PACKAGE_USAGE_STATS`）
   - **可选增强（Tier 2）**：授权 Shizuku，或通过电脑一次性执行 `adb shell pm grant io.github.f10w.today android.permission.DUMP`
   - **可选满血（Tier 3）**：授予 Root 权限并一键启动 `trackerd`（支持一键写入 Magisk / KernelSU / APatch `/data/adb/service.d/` 开机自启脚本）

---

## License

MIT
