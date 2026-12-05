package io.github.athenaguard;

import android.content.Context;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

import dalvik.system.BaseDexClassLoader;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "[AthenaGuard] ";
    private static final String TARGET_CLASS = "com.oplus.athena.systemservice.utils.q";

    private static final File XML_FILE = new File("/data/oplus/os/config/systemConfigList.xml");
    private static final File TXT_FILE = new File("/data/oplus/os/config/athena_nokill.txt");

    private static final int BLUETOOTH_APP_ID = 1002;
    private static final long RELOAD_CHECK_INTERVAL_MS = 2000L;

    private static final AtomicBoolean INIT_DONE = new AtomicBoolean(false);
    private static final AtomicBoolean ATHENA_HOOKED = new AtomicBoolean(false);

    private static volatile Set<String> cachedAllowSet = Collections.emptySet();
    private static volatile Set<String> cachedDenySet = Collections.emptySet();
    private static volatile long lastCheckTimeMs = 0L;
    private static volatile long lastXmlMtime = -2L;
    private static volatile long lastTxtMtime = -2L;
    private static final Object RELOAD_LOCK = new Object();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }
        if (!INIT_DONE.compareAndSet(false, true)) {
            return;
        }

        XposedBridge.log(TAG + "Initialized in system_server");
        reloadWhitelistIfNeeded(true);

        tryHookAthena(lpparam.classLoader);
        if (ATHENA_HOOKED.get()) {
            return;
        }

        try {
            XposedBridge.hookAllConstructors(BaseDexClassLoader.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (ATHENA_HOOKED.get()) {
                        return;
                    }
                    Object self = param.thisObject;
                    if (!(self instanceof ClassLoader)) {
                        return;
                    }
                    String desc = self.toString();
                    if (desc != null && desc.contains("Athena")) {
                        tryHookAthena((ClassLoader) self);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to hook BaseDexClassLoader: " + t);
        }
    }

    private static void tryHookAthena(ClassLoader classLoader) {
        if (classLoader == null || ATHENA_HOOKED.get()) {
            return;
        }
        Class<?> qClass = XposedHelpers.findClassIfExists(TARGET_CLASS, classLoader);
        if (qClass == null) {
            return;
        }
        synchronized (ATHENA_HOOKED) {
            if (ATHENA_HOOKED.get()) {
                return;
            }
            try {
                // 1. 拦截 o-kill: q.e(...)
                XposedHelpers.findAndHookMethod(
                        qClass, "e",
                        int.class, int.class, String.class, int.class, int.class, int.class,
                        String.class, String.class, Callable.class, Callable.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    int uid = (Integer) param.args[1];
                                    String procName = (String) param.args[2];
                                    int subReason = (Integer) param.args[5];
                                    if (isProtected(procName, uid)) {
                                        XposedBridge.log(TAG + "Blocked o-kill(" + subReason + "): " + procName + " uid=" + uid);
                                        param.setResult(Boolean.FALSE);
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "Error in q.e hook: " + t);
                                }
                            }
                        }
                );

                // 2. 拦截 o-stop: q.c(...)
                XposedHelpers.findAndHookMethod(
                        qClass, "c",
                        Context.class, String.class, int.class, int.class, int.class,
                        String.class, String.class, boolean.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    String pkgName = (String) param.args[1];
                                    int subReason = (Integer) param.args[4];
                                    if (isProtected(pkgName, -1)) {
                                        XposedBridge.log(TAG + "Blocked o-stop(" + subReason + "): " + pkgName);
                                        param.setResult(null);
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "Error in q.c hook: " + t);
                                }
                            }
                        }
                );

                // 3. 拦截 setPackageStoppedState: q.p(...)
                XposedHelpers.findAndHookMethod(
                        qClass, "p",
                        String.class, int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                try {
                                    String pkgName = (String) param.args[0];
                                    if (isProtected(pkgName, -1)) {
                                        XposedBridge.log(TAG + "Blocked setStopped: " + pkgName);
                                        param.setResult(null);
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "Error in q.p hook: " + t);
                                }
                            }
                        }
                );

                ATHENA_HOOKED.set(true);
                XposedBridge.log(TAG + "Successfully hooked " + TARGET_CLASS + " (e/c/p)");
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Failed to hook " + TARGET_CLASS + ": " + t);
            }
        }
    }

    private static boolean isProtected(String procOrPkg, int uid) {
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

    private static void reloadWhitelistIfNeeded(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastCheckTimeMs) < RELOAD_CHECK_INTERVAL_MS) {
            return;
        }
        synchronized (RELOAD_LOCK) {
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

            XposedBridge.log(TAG + "Reloaded whitelist: xml=" + xmlCount
                    + ", txt=" + txtCount + ", deny=" + newDeny.size()
                    + ", total=" + newAllow.size());
        }
    }

    private static int parseSystemConfigXml(File file, Set<String> out) {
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
            XposedBridge.log(TAG + "XML parse error: " + t);
        }
        return count;
    }

    private static int parsePlainTxt(File file, Set<String> allowOut, Set<String> denyOut) {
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
            XposedBridge.log(TAG + "TXT parse error: " + t);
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
