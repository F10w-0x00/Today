# Today — 架构规格书与开源调研综合方案（SPEC v1.0）

> 本文档记录同类开源软件调研结论、极致省内存混合架构（Kotlin 原生 Views/Canvas + 纯 Rust 内核事件守护进程 `todayd`）、三档权限采集机制、二进制日志协议与 SQLite 数据模型。

---

## 1. 同类开源项目调研与借鉴矩阵

| 开源项目 | 细分领域 | 核心亮点 | 短板 / 避坑点 | Today 的吸收与改进 |
| :--- | :--- | :--- | :--- | :--- |
| **[UsageDirectPlus](https://github.com/aahmozart/UsageDirectPlus)** | App 使用统计 | Kotlin + 本地持久化 `UsageStatsManager.queryEvents()`，突破系统约 7–14 天历史保留上限 | 无电池曲线、无 Todo、仅无 Root 接口 | 吸收增量同步 `queryEvents` + 跨午夜会话切分 + 本地 SQLite 永久按天汇总 |
| **[ActivityWatch (aw-android)](https://github.com/ActivityWatch/aw-android)** | 跨平台时间追踪 | Kotlin + Rust (`aw-server-rust`) | 在手机端塞入完整 Rust HTTP 服务，APK 与内存偏重 | **核心取舍**：绝不在手机端跑 Rust Web Server；Rust 只负责 ~250KB、~1MB RSS 的极薄内核采集层 |
| **[ScreenTime](https://github.com/markusfisch/ScreenTime)** / **[Mindful](https://github.com/akaMrNagar/Mindful)** | 极简屏幕时间 | 零网络权限、纯离线隐私模型 | 依赖常驻通知保活，或偏重拦截管控 | 坚守 `AndroidManifest.xml` **零 `INTERNET` 权限**，不做主动强杀管控 |
| **[Battery-Monitor](https://github.com/tswistak/Battery-Monitor)** / **[Wattz](https://github.com/dubrowgn/wattz)** | 电池与充电曲线 | 电量/电流/功率/温度图表，多机型 sysfs 兼容 | 依赖 Java 前台服务 + 常驻通知，内存 30–60MB | 吸收跨高通/联发科/三星机型的 `current_now` 单位（µA/mA）与正负号自适应归一化算法 |
| **[PULSE Battery](https://github.com/privshell/pulse-battery)** / **[BetterBatteryStats](https://github.com/asksven/BetterBatteryStats)** | 深度耗电与唤醒 | Shizuku / Root 执行 `dumpsys batterystats` 提取每 App 唤醒与历史 | 偏极客诊断，无日常用量与 Todo 闭环 | 吸收 Shizuku `UserService` 零常驻按需拉取 `dumpsys batterystats` 的机制 |
| **[radiant-charging (`battd`)](https://github.com/radiant-smartcharging/radiant-charging)** | Root Rust 守护进程 | 纯 Rust 监听 Linux 内核 `AF_NETLINK` (`NETLINK_KOBJECT_UEVENT`) | 仅限智能充电控制 | **灵魂借鉴**：零轮询内核事件推送 + 充电期自适应 `timerfd` 采样，实现空闲 0.00% CPU、~1MB RSS |

---

## 2. 极致省内存架构总览

### 2.1 技术栈分工与内存哲学

1. **Android 前端 UI：纯 Kotlin + 原生 Android Views + Material 3 + 自绘 `Canvas` 图表**
   - **零重型框架**：不引入 Flutter、React Native、WebView、Jetpack Compose、Room、Hilt/Dagger、RxJava、OkHttp/Retrofit 或任何第三方图表库。
   - **原生 `SQLiteOpenHelper`（WAL 模式）**：直接复用系统内置 `libsqlite.so`，避免 ORM 注解反射与额外依赖体积。
   - **原生 `AppWidgetProvider`（`RemoteViews`）**：运行在系统桌面进程，本 App 关闭后前台进程可被完全回收至 **0 MB**。
   - **预期体量**：arm64-v8a R8 Release APK（含 `libtodayd.so`）约 **1.5–2.8 MB**；前台开启内存约 **25–45 MB PSS**；关闭后 **0 MB**。

2. **Root 原生守护进程 `todayd`：纯 Rust（零 Tokio / 零 SQLite / 零 Serde）**
   - 为什么用 Rust：Android Java/Kotlin 后台 `Service` 仅 ART 虚拟机底座就要占 25–65 MB PSS，且极易被国产 ROM 冻结杀掉；纯 Rust 静态可执行程序仅约 **200–350 KB**，常驻内存 **~0.8–1.5 MB RSS**，免疫 Android `lmkd` 与国产 ROM 后台管控。
   - 为什么不在 Rust 中直接写 SQLite：
     - 避免静态链接 `libsqlite3` 额外增加 1–3 MB 内存和 1 MB 二进制体积；
     - 彻底杜绝 Root (`uid=0`) 与 App (`uid=u0_aXXX`) 并发读写 SQLite `-wal`/`-shm` 引发的 SELinux 拒绝和锁死问题。
   - 解耦方案：`todayd` 仅以追加方式写入 **32 字节定长二进制日志**（`events.bin`，单日 2000 条仅 64 KB）；Android App 打开或低频同步时毫秒级批量摄入 SQLite 并安全消费截断。
   - 打包与运行方式：将交叉编译后的 Rust 可执行文件打包在 `app/src/main/jniLibs/<abi>/libtodayd.so`（启用 `useLegacyPackaging = true`），利用 Android 原生解压权限自动落地；Root 模式既支持 App 内按需 `su` 拉起，也支持一键安装 Magisk / KernelSU / APatch 开机自启脚本 `/data/adb/service.d/99-todayd.sh`。

### 2.2 系统分层图

```mermaid
flowchart TD
    subgraph App["Today Android App（关闭即释放 -> 0 MB）"]
        UI["MainActivity（单行杂志风日期头 + 三段胶囊切换：待办 / 用机 / 电量 + 莫奈动态取色）"]
        CHARTS["自绘 Canvas：HourlyUsageChartView + BatteryCurveView（渐变+预测尾段）+ MiniSparklineView + BatteryLevelBarView"]
        ETA["BatteryEstimator（内置离线自校准充至100% / 降至20% 预测引擎）"]
        TODO["Daily Todo（圆形勾选/滑删撤销/长按拖拽/状态栏静默待办卡片）"]
        WIDGET["TodayWidgetProvider（全宽杂志风 Bento 小部件 · 莫奈自适应）"]
        DB["TodayDbHelper（原生 SQLite WAL v3）"]
        UI --> CHARTS
        UI --> ETA
        UI --> TODO
        UI --> DB
        ETA --> DB
        WIDGET --> DB
    end

    subgraph Collectors["三档自适应采集调度层"]
        T1["Tier 1 无 Root（0 MB 常驻）\nUsageStats + NetworkStats + PowerBroadcast + 15m 原生 JobScheduler"]
        T2["Tier 2 Shizuku / ADB（0 MB 常驻）\n短生命周期 UserService 读取 dumpsys batterystats"]
        T3["Tier 3 Root（~1 MB Rust 常驻）\n摄入 todayd 二进制日志 + su dumpsys batterystats"]
    end

    subgraph Daemon["todayd（纯 Rust 原生守护进程，~250KB / ~1MB RSS）"]
        NL["AF_NETLINK KOBJECT_UEVENT\n监听 power_supply 变化（空闲 0% CPU）"]
        TF["自适应 timerfd\n仅充电时 15s 采样功率/温度，放电息屏 0 定时唤醒"]
        BIN["32B 定长二进制日志 events.bin"]
        NL --> BIN
        TF --> BIN
    end

    T1 --> DB
    T2 --> DB
    T3 --> DB
    BIN --> T3
```

---

## 3. `todayd` 32 字节二进制日志协议（v1）

每条记录严格为 **32 字节 Little-Endian**，零内存分配、零文本解析开销、自带魔数与校验防半写截断：

| 偏移 (Bytes) | 大小 | 类型 | 字段名 | 说明 |
| :---: | :---: | :---: | :--- | :--- |
| `0..2` | 2B | `[u8; 2]` | `magic` | 固定 `0x54, 0x44` (`"TD"`) |
| `2` | 1B | `u8` | `version` | 协议版本，当前为 `1` |
| `3` | 1B | `u8` | `flags` | bit0: `screen_on` (0/1), bit1..3: `status` (1=Charging, 2=Discharging, 3=Full, 4=NotCharging, 0=Unknown), bit4: `plugged_ac`, bit5: `plugged_usb`, bit6: `plugged_wireless` |
| `4..12` | 8B | `i64` | `ts_ms` | Unix 毫秒时间戳（`CLOCK_REALTIME`） |
| `12` | 1B | `u8` | `level` | 电量百分比 `0..=100` |
| `13` | 1B | `u8` | `reason` | 触发原因：1=Startup, 2=Uevent, 3=ChargingTimer, 4=Shutdown |
| `14..16` | 2B | `i16` | `temp_dc` | 电池温度，单位 `0.1℃`（如 `365` 表示 `36.5℃`；`-32768` 表示不可用） |
| `16..20` | 4B | `i32` | `current_ua` | 归一化瞬时电流，单位 `µA`（充电为正、放电为负；`i32::MIN` 表示不可用） |
| `20..24` | 4B | `i32` | `voltage_mv` | 电池电压，单位 `mV`（如 `4210` 表示 `4.21V`；`-1` 表示不可用） |
| `24..28` | 4B | `i32` | `charge_counter_uah` | 剩余电荷 `µAh`（可选硬件计数，`-1` 表示不可用） |
| `28..32` | 4B | `u32` | `checksum` | 前 28 字节 FNV-1a 32 位校验和，读取端自动丢弃异常半写帧 |

---

## 4. 跨机型电流归一化算法

Android 设备在 `/sys/class/power_supply/battery/current_now` 与 `BatteryManager.BATTERY_PROPERTY_CURRENT_NOW` 上存在严重的 OEM 碎片化：
1. **量纲差异**：高通/AOSP 主流返回微安（µA，例如 `1500000` = 1.5A），部分联发科/三星/早期华为机型返回毫安（mA，例如 `1500` = 1.5A）。
   - **启发式归一化**：若 `|raw| > 0 && |raw| < 25_000`（普通手机实际电流极少低于 25 mA 而又高于 25,000 mA，除待机微安极值外结合 `status` 判断），在 `|raw| <= 15_000` 时判定为 mA 并乘 `1000` 转为 µA；并支持用户在设置中查看/覆盖单位策略。
2. **符号差异**：部分内核充电为正、放电为负，部分内核（如部分 Pixel/小米内核）相反。
   - **状态强制对齐**：当 `status == Charging` 时强制取 `+|current_ua|`；当 `status == Discharging` 时强制取 `-|current_ua|`；`Full / NotCharging` 保持原符号，确保功率与趋势曲线在所有机型上语义一致。

---

## 5. SQLite 数据表结构（WAL 模式）

详见 `app/src/main/java/io/github/f10w/today/data/TodayDbHelper.kt`：
- `app_sessions`：精确 App 前台会话（含跨午夜切分，`day_key` 索引，默认保留 90 天）。
- `daily_app_stats`：按天永久保留的 App 时长、启动次数、流量（rx/tx）、唤醒次数、估算耗电 mAh。
- `daily_device_summary`：按天永久保留的亮屏总时长、解锁次数、累计充电/耗电百分比。
- `battery_cycles`：按每次插拔自动分段的充放电循环表（起止时间、起止电量、亮屏时长、均功率 mW、峰值温度）。
- `battery_samples`：电池曲线点位表（`ts_ms`, `day_key`, `cycle_id`, `level`, `status`, `screen_on`, `current_ua`, `voltage_mv`, `temp_dc`, `source`，默认保留 90 天）。
- `battery_rate_buckets`：内置离线自校准速率画像表（按 10% 电量分段的充电 CC-CV 曲线、混合/亮屏/待机放电速率、学习到的有效电池能量 `mWh`、充放电闭环偏差修正系数与观测准度，约 24 行常驻 < 4 KB）。
- `battery_eta_snapshots`：预测快照回验表（记录充至 100% / 降至 20% 预测基准并在实际到达目标或有效区间完成后闭环校验误差，自动滚动裁剪至最近 120 条）。
- `todos`：每日 Todo 表（`title`, `target_day`, `origin_day`, `is_done`, `sort_order`, `created_ms`, `completed_ms`, `rollover_enabled`，永久保留）。
- `app_labels`：已观测应用名缓存表（`package_name`, `label`），确保应用卸载后历史记录仍保留清晰可读名称并配合中性占位图标展示。
- `meta_kv`：轻量元数据表（增量同步游标、数据保留天数、主题偏好、顺延开关、权限配置等）。

---

## 6. 隐私与安全承诺

- `AndroidManifest.xml` 严禁声明 `android.permission.INTERNET` 与 `ACCESS_NETWORK_STATE`。
- 可选「状态栏显示待办」仅使用本地 `POST_NOTIFICATIONS` 与 `NotificationManager` 静默展示（`IMPORTANCE_LOW`），不启动前台 Service，保持 0 MB 后台常驻内存且无任何联网行为。
- 所有数据严格存储在应用私有目录 `/data/data/io.github.f10w.today/`（Root `todayd` 日志默认位于 `/data/adb/todayd/` 并在读取后即时截断）。
- 开源构建完全透明，通过 GitHub Actions 从源码自动交叉编译 Rust 守护进程与 Android APK，且 `backup/v0.2.5` 分支永久留作 0.2.5 回退基线。
