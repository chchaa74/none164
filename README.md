# AthenaGuard

自用的 ColorOS LSPosed 模块（Modern Xposed API 101，无界面，静态作用域 `system`），目前干三件事：

1. **拦 Athena 乱杀**：拦截 ColorOS Athena 的 `o-kill` / `o-stop` / `setPackageStoppedState`，防止蓝牙和后台白名单进程被开机 `boot_clear` 或后台内存清理误杀（例如蓝牙显示开但是里面却显示蓝牙已关闭）。
2. **强停 SystemUI 真重启**：对 `com.android.systemui` 点「强行停止」时，拦掉原生只清 `PendingIntent` 不杀进程的逻辑，改为直接 `SIGKILL` 触发系统界面自动重建，顺带解决强停后息屏显示倒计时失效的问题（晚上困得不行把手机放床边结果这bi息屏一直亮着结果被迫把手机屏幕对着床垫放。你问为什么当晚不先暂时关掉息屏显示？答案很简单，因为我懒）。
3. **修复蓝牙崩溃后死锁**：补齐 ColorOS `BluetoothManagerService.recoverBluetoothServiceFromError` 漏调 `oplusHandleUnbind()` 的原生 Bug，并在 `waitForBluetoothProcesseExit` 前兜底复位陈旧的 `mIsBluetoothBinded=true`，防止蓝牙崩溃后彻底关闭打不开、反复空转 `RESTARTED`。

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
  - `Successfully hooked BluetoothManagerService.recoverBluetoothServiceFromError`
  - `Successfully hooked OplusBluetoothManagerServiceExtImpl.waitForBluetoothProcesseExit`
- 实测强停系统界面时屏幕会黑一下自动回到锁屏，日志里会打 `Intercepted forceStop on com.android.systemui` 和 `Killed com.android.systemui pid=... for auto-restart`。

## 实现原理
- **Athena 拦截链路**：ColorOS 15 的 `Athena.apk` 由 `system_server` 在运行期动态加载，不在 `SYSTEMSERVERCLASSPATH` 里，模块启动时直接找类会落空。所以先 Hook `BaseDexClassLoader` 的构造函数，等抓到路径含 `Athena` 的 `ClassLoader` 后，再对 `com.oplus.athena.systemservice.utils.q` 下手：先对包装方法 `d`、`b` 做 `deoptimize` 防止 ART 内联，再拦截 `e`（`o-kill`，命中白名单返回 `false`）、`c`（`o-stop`，返回 `null`）和 `p`（`setPackageStoppedState`，返回 `null`）。
- **SystemUI 强停重建**：对 `com.android.systemui` 点强行停止会进入 `ActivityManagerService.forceStopPackageLocked`（11 参重载，3 参和 10 参包装方法同样先 `deoptimize`）。因为 SystemUI 是 `persistent` 进程且默认 `evenPersistent=false`，原生流程不会杀进程，只会清掉它注册的 `PendingIntent`——而 `AodUpdateManager` 只在初始化时创建一次 `mHideIntent` 并长期复用，被清空后息屏倒计时就会一直空转不灭屏。
- **那为什么不直接把 `evenPersistent` 改成 `true`**：实测改完进程确实会死，但 `forceStopPackageLocked` 底层给 `ProcessList.killPackageProcessesLSP` 传的是 `allowRestart=false`，紧接着还会调 `ActiveServices.forceStopPackageLocked` 把 `SystemUIService` 注销掉，结果系统界面仰卧起坐失败、直接卡死锁屏（当场就始了）。现在的做法是在 `doit == true` 且非卸载/非调用方重启时直接拦截返回 `true`，跳过破坏性清理；等 50ms 释放 AMS 锁后，通过 `IPackageManager.setPackageStoppedState` 把 `stopped` 复位为 `false`，再查出 PID 直接 `Process.killProcess`，走异常退出路径让 AMS 自动拉起新进程。
- **蓝牙崩溃死锁修复**：ColorOS 15 的 `BluetoothManagerService.unbindAndFinish` 会调用 `mOplusBms.oplusHandleUnbind()` 将 `mIsBluetoothBinded` 清零，但崩溃恢复路径 `recoverBluetoothServiceFromError` 置空 `mAdapter` 并 `unbindService` 后漏掉了这一步。导致后续重启或手动点击开关进入 `handleEnable` → `waitForBluetoothProcesseExit` 时，因 `mIsBluetoothBinded == true` 且旧进程残留，跳过 `forceStopPackageAsUser` 并返回 `true`，使 `handleEnable` 直接跳过 `doBind()` 永久卡死在 `OFF`。补丁在崩溃恢复后补调 `oplusHandleUnbind()`，并在进入 `waitForBluetoothProcesseExit` 前检测 `mAdapter == null && !isBinding()` 兜底清零。

## 限制

- 依赖当前 ROM 里 `Athena.apk` 的混淆类名（`com.oplus.athena.systemservice.utils.q`）以及 `services.jar` 的 11 参 `forceStopPackageLocked` 签名，大版本系统更新后如果 Hook 失败需要重新反编译核对。
- 只拦 Athena，不拦内核 `lmkd`（真吃满物理内存时仍会按系统优先级回收）。
- 依赖 GitHub Actions 自动编译 debug 包，每次重编的临时签名不同，更新前先卸载旧版（开了核心破解之类的就当我没说）。
