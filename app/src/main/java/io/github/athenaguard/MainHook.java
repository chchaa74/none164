package io.github.athenaguard;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;
import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

import dalvik.system.BaseDexClassLoader;
import io.github.libxposed.api.XposedModule;

public class MainHook extends XposedModule {

    private static final String TAG = "AthenaGuard";
    private static final String TARGET_CLASS = "com.oplus.athena.systemservice.utils.q";
    private static final String AMS_CLASS = "com.android.server.am.ActivityManagerService";
    private static final String BMS_CLASS = "com.android.server.bluetooth.BluetoothManagerService";
    private static final String OPLUS_BMS_EXT_CLASS = "com.android.server.bluetooth.OplusBluetoothManagerServiceExtImpl";
    private static final String OPLUS_SETTINGS_CLASS = "com.oplus.settings.OplusSettings";

    private static final File XML_FILE = new File("/data/oplus/os/config/systemConfigList.xml");
    private static final File TXT_FILE = new File("/data/oplus/os/config/athena_nokill.txt");

    private static final int BLUETOOTH_APP_ID = 1002;
    private static final long RELOAD_CHECK_INTERVAL_MS = 2000L;

    private final AtomicBoolean initDone = new AtomicBoolean(false);
    private final AtomicBoolean athenaHooked = new AtomicBoolean(false);
    private final AtomicBoolean batteryHooked = new AtomicBoolean(false);

    private volatile Set<String> cachedAllowSet = Collections.emptySet();
    private volatile Set<String> cachedDenySet = Collections.emptySet();
    private volatile long lastCheckTimeMs = 0L;
    private volatile long lastXmlMtime = -2L;
    private volatile long lastTxtMtime = -2L;
    private final Object reloadLock = new Object();

    public MainHook() {
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "Module loaded in process: " + param.getProcessName());
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        initInSystemServer(param.getClassLoader());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (!initDone.get() && "android".equals(pkg)) {
            initInSystemServer(param.getClassLoader());
        } else if ("com.oplus.battery".equals(pkg)) {
            hookBatteryStartupWrite(param.getClassLoader());
        }
    }

    private void hookBatteryStartupWrite(ClassLoader classLoader) {
        if (classLoader == null || !batteryHooked.compareAndSet(false, true)) {
            return;
        }
        try {
            Class<?> settingsClass = Class.forName(OPLUS_SETTINGS_CLASS, false, classLoader);
            Method writeConfig = settingsClass.getDeclaredMethod(
                    "writeConfig", Context.class, String.class, int.class
            );
            hook(writeConfig).intercept(chain -> {
                String path = (String) chain.getArg(1);
                if (isBlockedStartupConfig(path)) {
                    log(Log.INFO, TAG, "Blocked com.oplus.battery writeConfig: " + path);
                    throw new IOException("Blocked by AthenaGuard: " + path);
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "Successfully hooked OplusSettings.writeConfig in com.oplus.battery");
        } catch (Throwable t) {
            batteryHooked.set(false);
            log(Log.ERROR, TAG, "Failed to hook OplusSettings.writeConfig: " + t);
        }
    }

    private static boolean isBlockedStartupConfig(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String name = path;
        int slash = path.lastIndexOf('/');
        if (slash >= 0) {
            name = path.substring(slash + 1);
        }
        return "startup_manager.xml".equals(name)
                || "sys_startup_v3_config_list.xml".equals(name)
                || "sys_startup_policy_config.xml".equals(name)
                || "autostart_white_list.txt".equals(name)
                || "associate_white_list.txt".equals(name)
                || "autostart_hide_list.txt".equals(name)
                || "associate_hide_list.txt".equals(name);
    }

    private void initInSystemServer(ClassLoader classLoader) {
        if (!initDone.compareAndSet(false, true)) {
            return;
        }

        log(Log.INFO, TAG, "Initialized in system_server");
        reloadWhitelistIfNeeded(true);
        hookForceStopSystemUi(classLoader);
        hookBluetoothDeadlockFix(classLoader);

        tryHookAthena(classLoader);
        if (athenaHooked.get()) {
            return;
        }

        try {
            for (Constructor<?> ctor : BaseDexClassLoader.class.getDeclaredConstructors()) {
                hook(ctor).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!athenaHooked.get()) {
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof ClassLoader) {
                                String desc = self.toString();
                                if (desc != null && desc.contains("Athena")) {
                                    tryHookAthena((ClassLoader) self);
                                }
                            }
                        } catch (Throwable t) {
                            log(Log.ERROR, TAG, "Error in BaseDexClassLoader hook: " + t);
                        }
                    }
                    return result;
                });
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook BaseDexClassLoader: " + t);
        }
    }

    private void hookBluetoothDeadlockFix(ClassLoader classLoader) {
        if (classLoader == null) {
            return;
        }

        // 1. 治本：补齐 recoverBluetoothServiceFromError 漏掉的 oplusHandleUnbind()
        try {
            Class<?> bmsClass = Class.forName(BMS_CLASS, false, classLoader);
            Field adapterField = bmsClass.getDeclaredField("mAdapter");
            adapterField.setAccessible(true);
            Field oplusBmsField = bmsClass.getDeclaredField("mOplusBms");
            oplusBmsField.setAccessible(true);

            try {
                Class<?> handlerClass = Class.forName(BMS_CLASS + "$BluetoothHandler", false, classLoader);
                Method handleMsg = handlerClass.getDeclaredMethod("handleMessage", android.os.Message.class);
                deoptimize(handleMsg);
            } catch (Throwable ignored) {
            }

            Method recoverMethod = bmsClass.getDeclaredMethod("recoverBluetoothServiceFromError", boolean.class);
            hook(recoverMethod).intercept(chain -> {
                Object res = chain.proceed();
                try {
                    Object bms = chain.getThisObject();
                    if (bms != null && adapterField.get(bms) == null) {
                        Object oplusBms = oplusBmsField.get(bms);
                        if (oplusBms != null) {
                            Method unbind = oplusBms.getClass().getMethod("oplusHandleUnbind");
                            unbind.invoke(oplusBms);
                            log(Log.INFO, TAG, "Bluetooth fix: called oplusHandleUnbind() after recoverBluetoothServiceFromError");
                        }
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "Error in recoverBluetoothServiceFromError hook: " + t);
                }
                return res;
            });

            log(Log.INFO, TAG, "Successfully hooked BluetoothManagerService.recoverBluetoothServiceFromError");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook recoverBluetoothServiceFromError: " + t);
        }

        // 2. 兜底：进入 waitForBluetoothProcesseExit 前纠正陈旧的 mIsBluetoothBinded=true
        try {
            Class<?> bmsClass = Class.forName(BMS_CLASS, false, classLoader);
            Class<?> extClass = Class.forName(OPLUS_BMS_EXT_CLASS, false, classLoader);

            Field bindedField = extClass.getDeclaredField("mIsBluetoothBinded");
            bindedField.setAccessible(true);
            Field bmsField = extClass.getDeclaredField("mBms");
            bmsField.setAccessible(true);
            Field adapterField = bmsClass.getDeclaredField("mAdapter");
            adapterField.setAccessible(true);
            Method isBindingMethod = bmsClass.getDeclaredMethod("isBinding");
            isBindingMethod.setAccessible(true);
            Method oplusUnbindMethod = extClass.getDeclaredMethod("oplusHandleUnbind");
            oplusUnbindMethod.setAccessible(true);

            try {
                Method handleEnable = bmsClass.getDeclaredMethod("handleEnable", boolean.class);
                deoptimize(handleEnable);
            } catch (Throwable ignored) {
            }

            Method waitExitMethod = extClass.getDeclaredMethod("waitForBluetoothProcesseExit");
            hook(waitExitMethod).intercept(chain -> {
                try {
                    Object ext = chain.getThisObject();
                    if (ext != null && bindedField.getBoolean(ext)) {
                        Object bms = bmsField.get(ext);
                        if (bms != null) {
                            Object adapter = adapterField.get(bms);
                            boolean binding = Boolean.TRUE.equals(isBindingMethod.invoke(bms));
                            if (adapter == null && !binding) {
                                oplusUnbindMethod.invoke(ext);
                                log(Log.INFO, TAG, "Bluetooth fix: cleared stale mIsBluetoothBinded=true before waitForBluetoothProcesseExit");
                            }
                        }
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "Error in waitForBluetoothProcesseExit hook: " + t);
                }
                return chain.proceed();
            });

            log(Log.INFO, TAG, "Successfully hooked OplusBluetoothManagerServiceExtImpl.waitForBluetoothProcesseExit");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook waitForBluetoothProcesseExit: " + t);
        }
    }

    private void hookForceStopSystemUi(ClassLoader classLoader) {
        if (classLoader == null) {
            return;
        }
        try {
            Class<?> amsClass = Class.forName(AMS_CLASS, false, classLoader);

            try {
                Method m3 = amsClass.getDeclaredMethod(
                        "forceStopPackageLocked",
                        String.class, int.class, String.class
                );
                deoptimize(m3);
            } catch (Throwable ignored) {
            }
            try {
                Method m10 = amsClass.getDeclaredMethod(
                        "forceStopPackageLocked",
                        String.class, int.class,
                        boolean.class, boolean.class, boolean.class,
                        boolean.class, boolean.class, boolean.class,
                        int.class, String.class
                );
                deoptimize(m10);
            } catch (Throwable ignored) {
            }

            Method m11 = amsClass.getDeclaredMethod(
                    "forceStopPackageLocked",
                    String.class, int.class,
                    boolean.class, boolean.class, boolean.class,
                    boolean.class, boolean.class, boolean.class,
                    int.class, String.class, int.class
            );

            hook(m11).intercept(chain -> {
                boolean handled = false;
                try {
                    String pkg = (String) chain.getArg(0);
                    boolean callerWillRestart = Boolean.TRUE.equals(chain.getArg(2));
                    boolean doit = Boolean.TRUE.equals(chain.getArg(4));
                    boolean evenPersistent = Boolean.TRUE.equals(chain.getArg(5));
                    boolean uninstalling = Boolean.TRUE.equals(chain.getArg(6));
                    if ("com.android.systemui".equals(pkg)
                            && doit && !evenPersistent && !uninstalling && !callerWillRestart) {
                        Object ams = chain.getThisObject();
                        int userId = (Integer) chain.getArg(8);
                        String reason = String.valueOf(chain.getArg(9));
                        log(Log.INFO, TAG, "Intercepted forceStop on com.android.systemui (reason="
                                + reason + "), switching to SIGKILL respawn");
                        handled = true;
                        scheduleKillSystemUi(ams, userId);
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "Error in forceStopPackageLocked hook: " + t);
                    handled = false;
                }
                if (handled) {
                    return Boolean.TRUE;
                }
                return chain.proceed();
            });

            log(Log.INFO, TAG, "Successfully hooked ActivityManagerService.forceStopPackageLocked (11-arg)");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook forceStopPackageLocked: " + t);
        }
    }

    private void scheduleKillSystemUi(final Object ams, final int userId) {
        Thread worker = new Thread(() -> {
            try {
                // 等待 forceStopPackageLocked  退出并释放 AMS 锁
                Thread.sleep(50L);

                // 复位外层 forceStopPackageAsUser 可能刚写入的 stopped 状态
                int targetUser = userId >= 0 ? userId : 0;
                try {
                    Class<?> appGlobals = Class.forName("android.app.AppGlobals");
                    Object pm = appGlobals.getMethod("getPackageManager").invoke(null);
                    if (pm != null) {
                        pm.getClass()
                                .getMethod("setPackageStoppedState", String.class, boolean.class, int.class)
                                .invoke(pm, "com.android.systemui", Boolean.FALSE, targetUser);
                    }
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "Failed to reset stopped state for SystemUI: " + t);
                }

                // 通过 AMS 查询当前 SystemUI PID 并直接 SIGKILL，触发 AMS 正常自动重建
                Method getProcs = ams.getClass().getMethod("getRunningAppProcesses");
                @SuppressWarnings("unchecked")
                List<ActivityManager.RunningAppProcessInfo> procs =
                        (List<ActivityManager.RunningAppProcessInfo>) getProcs.invoke(ams);
                int killed = 0;
                if (procs != null) {
                    for (ActivityManager.RunningAppProcessInfo info : procs) {
                        if (info != null && "com.android.systemui".equals(info.processName) && info.pid > 0) {
                            Process.killProcess(info.pid);
                            killed++;
                            log(Log.INFO, TAG, "Killed com.android.systemui pid=" + info.pid + " for auto-restart");
                        }
                    }
                }
                if (killed == 0) {
                    log(Log.WARN, TAG, "No running com.android.systemui process found to kill");
                }
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to respawn com.android.systemui: " + t);
            }
        }, "AthenaGuard-RespawnSysUI");
        worker.setDaemon(true);
        worker.start();
    }

    private void tryHookAthena(ClassLoader classLoader) {
        if (classLoader == null || athenaHooked.get()) {
            return;
        }
        Class<?> qClass;
        try {
            qClass = Class.forName(TARGET_CLASS, false, classLoader);
        } catch (Throwable ignored) {
            return;
        }

        synchronized (athenaHooked) {
            if (athenaHooked.get()) {
                return;
            }
            try {
                try {
                    Method methodD = qClass.getDeclaredMethod(
                            "d",
                            int.class, int.class, String.class, int.class, int.class, int.class,
                            String.class, String.class
                    );
                    deoptimize(methodD);
                } catch (Throwable ignored) {
                }
                try {
                    Method methodB = qClass.getDeclaredMethod(
                            "b",
                            Context.class, String.class, int.class, int.class, int.class,
                            String.class, String.class
                    );
                    deoptimize(methodB);
                } catch (Throwable ignored) {
                }

                // 1. 拦截 o-kill: q.e(...)
                Method methodE = qClass.getDeclaredMethod(
                        "e",
                        int.class, int.class, String.class, int.class, int.class, int.class,
                        String.class, String.class, Callable.class, Callable.class
                );
                hook(methodE).intercept(chain -> {
                    boolean blocked = false;
                    try {
                        int uid = (Integer) chain.getArg(1);
                        String procName = (String) chain.getArg(2);
                        int subReason = (Integer) chain.getArg(5);
                        if (isProtected(procName, uid)) {
                            log(Log.INFO, TAG, "Blocked o-kill(" + subReason + "): " + procName + " uid=" + uid);
                            blocked = true;
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "Error in q.e hook: " + t);
                    }
                    if (blocked) {
                        return Boolean.FALSE;
                    }
                    return chain.proceed();
                });

                // 2. 拦截 o-stop: q.c(...)
                Method methodC = qClass.getDeclaredMethod(
                        "c",
                        Context.class, String.class, int.class, int.class, int.class,
                        String.class, String.class, boolean.class
                );
                hook(methodC).intercept(chain -> {
                    boolean blocked = false;
                    try {
                        String pkgName = (String) chain.getArg(1);
                        int subReason = (Integer) chain.getArg(4);
                        if (isProtected(pkgName, -1)) {
                            log(Log.INFO, TAG, "Blocked o-stop(" + subReason + "): " + pkgName);
                            blocked = true;
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "Error in q.c hook: " + t);
                    }
                    if (blocked) {
                        return null;
                    }
                    return chain.proceed();
                });

                // 3. 拦截 setPackageStoppedState: q.p(...)
                Method methodP = qClass.getDeclaredMethod("p", String.class, int.class);
                hook(methodP).intercept(chain -> {
                    boolean blocked = false;
                    try {
                        String pkgName = (String) chain.getArg(0);
                        if (isProtected(pkgName, -1)) {
                            log(Log.INFO, TAG, "Blocked setStopped: " + pkgName);
                            blocked = true;
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "Error in q.p hook: " + t);
                    }
                    if (blocked) {
                        return null;
                    }
                    return chain.proceed();
                });

                athenaHooked.set(true);
                log(Log.INFO, TAG, "Successfully hooked " + TARGET_CLASS + " (e/c/p)");
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "Failed to hook " + TARGET_CLASS + ": " + t);
            }
        }
    }

    private boolean isProtected(String procOrPkg, int uid) {
        if (uid >= 0 && (uid % 100000) == BLUETOOTH_APP_ID) {
            return true;
        }
        if (procOrPkg == null || procOrPkg.isEmpty()) {
            return false;
        }

        String basePkg = procOrPkg;
        int colon = procOrPkg.indexOf(':');
        if (colon > 0) {
            basePkg = procOrPkg.substring(0, colon);
        }

        if ("com.android.bluetooth".equals(basePkg) || "com.coloros.alarmclock".equals(basePkg)) {
            return true;
        }

        reloadWhitelistIfNeeded(false);

        Set<String> deny = cachedDenySet;
        if (deny.contains(procOrPkg) || deny.contains(basePkg)) {
            return false;
        }

        Set<String> allow = cachedAllowSet;
        return allow.contains(procOrPkg) || allow.contains(basePkg);
    }

    private void reloadWhitelistIfNeeded(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastCheckTimeMs) < RELOAD_CHECK_INTERVAL_MS) {
            return;
        }
        synchronized (reloadLock) {
            now = System.currentTimeMillis();
            if (!force && (now - lastCheckTimeMs) < RELOAD_CHECK_INTERVAL_MS) {
                return;
            }
            lastCheckTimeMs = now;

            long xmlMtime = XML_FILE.exists() ? XML_FILE.lastModified() : -1L;
            long txtMtime = TXT_FILE.exists() ? TXT_FILE.lastModified() : -1L;
            if (!force && xmlMtime == lastXmlMtime && txtMtime == lastTxtMtime) {
                return;
            }

            Set<String> newAllow = new HashSet<>();
            Set<String> newDeny = new HashSet<>();
            int xmlCount = 0;
            int txtCount = 0;

            if (xmlMtime != -1L) {
                xmlCount = parseSystemConfigXml(XML_FILE, newAllow);
            }
            if (txtMtime != -1L) {
                txtCount = parsePlainTxt(TXT_FILE, newAllow, newDeny);
            }

            cachedAllowSet = Collections.unmodifiableSet(newAllow);
            cachedDenySet = Collections.unmodifiableSet(newDeny);
            lastXmlMtime = xmlMtime;
            lastTxtMtime = txtMtime;

            log(Log.INFO, TAG, "Reloaded whitelist: xml=" + xmlCount
                    + ", txt=" + txtCount + ", deny=" + newDeny.size()
                    + ", total=" + newAllow.size());
        }
    }

    private int parseSystemConfigXml(File file, Set<String> out) {
        int count = 0;
        try (FileInputStream fis = new FileInputStream(file)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(fis, "UTF-8");
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("ProtectSelfWhiteList".equals(tag) || "KillRestartServiceProNew".equals(tag)) {
                        String val = cleanLine(parser.nextText());
                        if (!val.isEmpty() && out.add(val)) {
                            count++;
                        }
                    }
                }
                event = parser.next();
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "XML parse error: " + t);
        }
        return count;
    }

    private int parsePlainTxt(File file, Set<String> allowOut, Set<String> denyOut) {
        int count = 0;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String val = cleanLine(line);
                if (val.isEmpty() || val.startsWith("#")) {
                    continue;
                }
                if (val.startsWith("!")) {
                    String excluded = cleanLine(val.substring(1));
                    if (!excluded.isEmpty()) {
                        denyOut.add(excluded);
                    }
                } else if (allowOut.add(val)) {
                    count++;
                }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "TXT parse error: " + t);
        }
        return count;
    }

    private static String cleanLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\u200B", "").replace("\uFEFF", "").trim();
    }
}
