# AthenaGuard

自用的 ColorOS LSPosed 模块（Modern Xposed API 101，无界面，静态作用域 `system`），目前只干两件事：

1. **拦 Athena 乱杀**：ColorOS 的 `o-kill(35)`（开机 `boot_clear`）和 `o-kill(4010/4012)` 不认系统自带的白名单，会直接干掉蓝牙和后台常驻工具。模块在 `system_server` 里捕获动态加载的 `Athena.apk`，直接拦截 `com.oplus.athena.systemservice.utils.q` 的 `e`（o-kill）、`c`（o-stop）和 `p`（setPackageStoppedState）。
2. **强停 SystemUI 真重启**：对 `com.android.systemui` 点「强行停止」时，原生逻辑因为它是 `persistent` 进程只清掉了 `PendingIntent` 却不杀进程，导致息屏显示的 `mHideIntent` 成空壳、息屏倒计时失效。模块 Hook 了 `ActivityManagerService.forceStopPackageLocked`（11 参重载），仅针对 `com.android.systemui` 且 `doit == true` 时把 `evenPersistent` 置为 `true`，让进程直接重建。

## 白名单规则

模块跑在 `system_server`（UID 1000）里，直接读 `/data/oplus/os/config/` 下的文件，修改后 2 秒内热重载，不用重启：

- **写死保底**：`com.android.bluetooth`（含 UID 1002）、`com.coloros.alarmclock`。
- **自动读取系统配置**：`/data/oplus/os/config/systemConfigList.xml` 中的 `ProtectSelfWhiteList` 和 `KillRestartServiceProNew`。
- **自定义增删名单**（可选）：`/data/oplus/os/config/athena_nokill.txt`，一行一个包名或子进程名，支持 `#` 注释；想排除 XML 里某个包，前面加 `!`（如 `!com.coloros.weather2`）。文件属主和权限保持 `system:system`、`600` 即可。

## 使用与排错

- 装完在 LSPosed 里开启开关，作用域已写死为 `system`（系统框架），重启生效。
- 在 LSPosed 日志里搜 `AthenaGuard`，正常情况下能看到两条 Hook 成功记录：
  - `Successfully hooked ActivityManagerService.forceStopPackageLocked (11-arg)`
  - `Successfully hooked com.oplus.athena.systemservice.utils.q (e/c/p)`
- 实测强停系统界面时屏幕会黑一下回到锁屏，日志里会打 `Force-killing persistent com.android.systemui`。

## 限制

- 依赖当前 ROM 里 `Athena.apk` 的混淆类名（`com.oplus.athena.systemservice.utils.q`）以及 `services.jar` 的 11 参 `forceStopPackageLocked` 签名，大版本系统更新后如果 Hook 失败需要重新反编译核对。
- 只拦 Athena，不拦内核 `lmkd`（真吃满物理内存时仍会按系统优先级回收）。
- 依赖 GitHub Actions 自动编译 debug 包，每次重编的临时签名不同，更新前先卸载旧版（如果你启用了核心破解等绕过签名校验的模块那当我没说）。
