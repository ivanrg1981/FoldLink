package com.foldlink.agent;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.IBinder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight transient ADB shell agent (UID 2000, com.android.shell) that runs ONLY for the
 * lifetime of an active FoldLink Samsung DeX virtual display session.
 *
 * Why this agent exists:
 * 1. Ensures the scrcpy virtual display stays in WINDOWING_MODE_FREEFORM (5) via IWindowManager.
 * 2. Solves Android 16/17 + Samsung One UI 9 existing-task fullscreen reactivation:
 *    when an app (e.g. WhatsApp) already had a fullscreen task in Recents on Display #0, launching
 *    it from the DeX taskbar moves that task onto the DeX virtual display while keeping its saved
 *    WINDOWING_MODE_FULLSCREEN (1) even when the display default is freeform (5).
 * 3. Uses Android's standard WindowContainerTransaction + IWindowOrganizerController (accessible to
 *    com.android.shell via MANAGE_ACTIVITY_TASKS) to atomically convert newly appeared fullscreen
 *    app tasks on the DeX display into movable, resizable floating desktop windows with cascaded
 *    bounds, while NEVER touching Home/Launcher/Taskbar/SystemUI and NEVER fighting a user who
 *    later maximizes a window manually.
 *
 * Exits cleanly on stdin EOF, "QUIT", or when the target virtual display is removed.
 */
public final class DexWindowAgent {

    private static final int WINDOWING_MODE_UNDEFINED = 0;
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_FREEFORM = 5;

    private static final int ACTIVITY_TYPE_UNDEFINED = 0;
    private static final int ACTIVITY_TYPE_STANDARD = 1;

    private static final int TRANSIT_CHANGE = 6;
    private static final int RESIZE_MODE_USER = 1;
    private static final int RESIZEABLE_MODE_RESIZEABLE = 1;
    private static final int RESIZEABLE_MODE_USER_FORCED = 3;

    private static final long POLL_INTERVAL_MS = 300L;
    private static final long LAUNCH_SETTLE_MS = 160L;
    private static final long DISPLAY_CHECK_INTERVAL_MS = 2500L;

    private static final Set<String> EXCLUDED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.sec.android.app.launcher",
            "com.sec.android.app.desktoplauncher",
            "com.android.systemui",
            "com.sec.android.dexsystemui",
            "com.samsung.desktopsystemui",
            "com.samsung.android.honeyboard",
            "com.samsung.android.app.cocktailbarservice",
            "com.samsung.android.app.smartcapture",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.foldlink.companion",
            "android"
    ));

    private static final AtomicBoolean sRunning = new AtomicBoolean(true);
    private static final AtomicBoolean sEnforceFreeform = new AtomicBoolean(true);
    private static final AtomicBoolean sCascadeRequested = new AtomicBoolean(false);
    private static final AtomicBoolean sModeSyncRequested = new AtomicBoolean(false);

    private static final Object sWakeLock = new Object();

    @SuppressLint("PrivateApi,DiscouragedPrivateApi")
    public static void main(String[] args) {
        if (args == null || args.length < 3) {
            emit("ERR|usage: DexWindowAgent <displayId> <width> <height> [freeform=1|0]");
            return;
        }

        final int displayId;
        int displayW;
        int displayH;
        try {
            displayId = Integer.parseInt(args[0]);
            displayW = Integer.parseInt(args[1]);
            displayH = Integer.parseInt(args[2]);
            if (args.length >= 4) {
                sEnforceFreeform.set(!"0".equals(args[3].trim()));
            }
        } catch (NumberFormatException e) {
            emit("ERR|invalid args: " + e.getMessage());
            return;
        }

        if (displayId <= 0 || displayW < 320 || displayH < 320) {
            emit("ERR|invalid display params id=" + displayId + " size=" + displayW + "x" + displayH);
            return;
        }

        tryExemptHiddenApis();

        Object wm = getSystemInterface("window", "android.view.IWindowManager");
        Object atm = getSystemInterface("activity_task", "android.app.IActivityTaskManager");
        Object dm = getSystemInterface("display", "android.hardware.display.IDisplayManager");
        Object woc = obtainWindowOrganizerController(atm);

        emit("READY|id=" + displayId + "|size=" + displayW + "x" + displayH
                + "|wm=" + (wm != null) + "|atm=" + (atm != null)
                + "|woc=" + (woc != null) + "|enforce=" + sEnforceFreeform.get());

        if (wm != null) {
            applyDisplayWindowingMode(wm, displayId,
                    sEnforceFreeform.get() ? WINDOWING_MODE_FREEFORM : WINDOWING_MODE_FULLSCREEN);
        }

        if (atm == null) {
            emit("ERR|IActivityTaskManager unavailable");
            return;
        }

        startStdinListener();

        final Set<Integer> handledTaskIds = new HashSet<>();
        final Map<Integer, Long> firstSeenFullMs = new HashMap<>();
        final Map<Integer, Integer> retryCounts = new HashMap<>();
        int cascadeIndex = 0;
        long lastDisplayCheckMs = 0L;

        while (sRunning.get()) {
            try {
                long now = System.currentTimeMillis();

                // Periodically verify target virtual display is still alive so agent never leaks
                if (dm != null && (now - lastDisplayCheckMs) >= DISPLAY_CHECK_INTERVAL_MS) {
                    lastDisplayCheckMs = now;
                    int[] liveSize = queryDisplaySize(dm, displayId);
                    if (liveSize == null) {
                        emit("EXIT|display_gone|id=" + displayId);
                        break;
                    }
                    if (liveSize[0] >= 320 && liveSize[1] >= 320) {
                        displayW = liveSize[0];
                        displayH = liveSize[1];
                    }
                }

                if (sModeSyncRequested.getAndSet(false) && wm != null) {
                    boolean freeform = sEnforceFreeform.get();
                    applyDisplayWindowingMode(wm, displayId,
                            freeform ? WINDOWING_MODE_FREEFORM : WINDOWING_MODE_FULLSCREEN);
                    if (freeform) {
                        handledTaskIds.clear();
                        firstSeenFullMs.clear();
                        retryCounts.clear();
                    }
                }

                boolean forceCascade = sCascadeRequested.getAndSet(false);
                if (forceCascade) {
                    sEnforceFreeform.set(true);
                    if (wm != null) {
                        applyDisplayWindowingMode(wm, displayId, WINDOWING_MODE_FREEFORM);
                    }
                    handledTaskIds.clear();
                    firstSeenFullMs.clear();
                    retryCounts.clear();
                    cascadeIndex = 0;
                }

                if (sEnforceFreeform.get()) {
                    List<?> tasks = queryTasksOnDisplay(atm, displayId);
                    Set<Integer> liveIds = new HashSet<>();

                    if (tasks != null) {
                        for (Object taskObj : tasks) {
                            TaskSnapshot snap = inspectTask(taskObj, displayId);
                            if (snap == null) continue;
                            liveIds.add(snap.taskId);

                            if (!snap.visible) continue;
                            if (!isEligibleAppTask(snap)) continue;

                            if (handledTaskIds.contains(snap.taskId)) continue;

                            boolean needsFreeform = forceCascade || needsWindowingConversion(snap, displayW, displayH);
                            if (!needsFreeform) {
                                handledTaskIds.add(snap.taskId);
                                emit("ALREADY_FREEFORM|task=" + snap.taskId + "|pkg=" + snap.packageName
                                        + "|bounds=" + rectToStr(snap.bounds));
                                continue;
                            }

                            if (!forceCascade) {
                                Long firstSeen = firstSeenFullMs.get(snap.taskId);
                                if (firstSeen == null) {
                                    firstSeenFullMs.put(snap.taskId, now);
                                    continue;
                                }
                                if ((now - firstSeen) < LAUNCH_SETTLE_MS) {
                                    continue;
                                }
                            }

                            Rect targetBounds = computeDesktopWindowBounds(displayW, displayH, cascadeIndex);
                            String methodUsed = convertTaskToFreeform(
                                    atm, woc, snap, targetBounds, displayId, displayW, displayH
                            );

                            TaskSnapshot after = findTaskById(queryTasksOnDisplay(atm, displayId), snap.taskId, displayId);
                            int afterMode = after != null ? after.windowingMode : -1;
                            Rect afterBounds = after != null ? after.bounds : null;
                            boolean success = afterMode == WINDOWING_MODE_FREEFORM
                                    && (afterBounds == null || !isFullDisplayBounds(afterBounds, displayW, displayH));

                            int attempts = (retryCounts.containsKey(snap.taskId) ? retryCounts.get(snap.taskId) : 0) + 1;
                            retryCounts.put(snap.taskId, attempts);

                            emit("CONVERT|task=" + snap.taskId + "|pkg=" + snap.packageName
                                    + "|before=" + snap.windowingMode + "|after=" + afterMode
                                    + "|bounds=" + rectToStr(afterBounds != null ? afterBounds : targetBounds)
                                    + "|method=" + methodUsed + "|ok=" + success + "|try=" + attempts);

                            if (success || attempts >= 3) {
                                handledTaskIds.add(snap.taskId);
                                firstSeenFullMs.remove(snap.taskId);
                                cascadeIndex++;
                            }
                        }
                    }

                    // Drop tasks that were closed or moved off this display so reopening windows them again
                    handledTaskIds.retainAll(liveIds);
                    firstSeenFullMs.keySet().retainAll(liveIds);
                    retryCounts.keySet().retainAll(liveIds);
                }
            } catch (Throwable t) {
                emit("WARN|loop:" + t.getClass().getSimpleName() + ":" + t.getMessage());
            }

            synchronized (sWakeLock) {
                if (sRunning.get() && !sCascadeRequested.get() && !sModeSyncRequested.get()) {
                    try {
                        sWakeLock.wait(POLL_INTERVAL_MS);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        }
        emit("BYE|id=" + displayId);
    }

    private static void startStdinListener() {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String cmd = line.trim();
                    if (cmd.isEmpty()) continue;
                    if ("QUIT".equalsIgnoreCase(cmd)) {
                        sRunning.set(false);
                        wakeMainLoop();
                        return;
                    } else if ("ENFORCE_ON".equalsIgnoreCase(cmd)) {
                        sEnforceFreeform.set(true);
                        sModeSyncRequested.set(true);
                        wakeMainLoop();
                    } else if ("ENFORCE_OFF".equalsIgnoreCase(cmd)) {
                        sEnforceFreeform.set(false);
                        sModeSyncRequested.set(true);
                        wakeMainLoop();
                    } else if ("CASCADE_NOW".equalsIgnoreCase(cmd)) {
                        sCascadeRequested.set(true);
                        wakeMainLoop();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                // stdin EOF means parent ADB channel closed -> exit immediately
                sRunning.set(false);
                wakeMainLoop();
            }
        }, "DexWindowAgent-Stdin");
        t.setDaemon(true);
        t.start();
    }

    private static void wakeMainLoop() {
        synchronized (sWakeLock) {
            sWakeLock.notifyAll();
        }
    }

    private static boolean isEligibleAppTask(TaskSnapshot snap) {
        if (snap.activityType != ACTIVITY_TYPE_STANDARD && snap.activityType != ACTIVITY_TYPE_UNDEFINED) {
            return false;
        }
        if (snap.packageName == null || snap.packageName.isEmpty()) {
            return false;
        }
        if (EXCLUDED_PACKAGES.contains(snap.packageName)) {
            return false;
        }
        String lower = snap.packageName.toLowerCase();
        if (lower.contains("launcher") || lower.contains("systemui") || lower.contains("inputmethod")) {
            return false;
        }
        return true;
    }

    private static boolean needsWindowingConversion(TaskSnapshot snap, int displayW, int displayH) {
        if (snap.windowingMode == WINDOWING_MODE_FULLSCREEN || snap.windowingMode == WINDOWING_MODE_UNDEFINED) {
            return true;
        }
        if (snap.windowingMode == WINDOWING_MODE_FREEFORM && isFullDisplayBounds(snap.bounds, displayW, displayH)) {
            return true;
        }
        return false;
    }

    private static boolean isFullDisplayBounds(Rect bounds, int displayW, int displayH) {
        if (bounds == null || bounds.isEmpty()) return true;
        return bounds.width() >= (int) (displayW * 0.94f)
                && bounds.height() >= (int) (displayH * 0.85f);
    }

    static Rect computeDesktopWindowBounds(int displayW, int displayH, int cascadeIndex) {
        int taskbarH = Math.max(72, Math.min(128, (int) (displayH * 0.08f)));
        int usableW = displayW;
        int usableH = Math.max(400, displayH - taskbarH);

        int winW = Math.max(680, Math.min(1200, (int) (usableW * 0.56f)));
        int winH = Math.max(500, Math.min(900, (int) (usableH * 0.78f)));
        winW = Math.min(winW, usableW - 48);
        winH = Math.min(winH, usableH - 48);

        int slot = ((cascadeIndex % 6) + 6) % 6;
        int offsetX = (slot - 2) * 44;
        int offsetY = (slot - 2) * 32;

        int baseLeft = (usableW - winW) / 2;
        int baseTop = Math.max(24, (usableH - winH) / 2 - 12);

        int left = Math.max(24, Math.min(usableW - winW - 24, baseLeft + offsetX));
        int top = Math.max(24, Math.min(usableH - winH - 20, baseTop + offsetY));

        return new Rect(left, top, left + winW, top + winH);
    }

    private static String convertTaskToFreeform(
            Object atm,
            Object woc,
            TaskSnapshot snap,
            Rect targetBounds,
            int displayId,
            int displayW,
            int displayH
    ) {
        // 1. Mark task resizeable so even non-resizable apps accept freeform bounds
        trySetTaskResizeable(atm, snap.taskId);

        // 2. Path A: Standard WindowContainerTransaction via IWindowOrganizerController.applyTransaction
        if (woc != null && snap.token != null) {
            if (tryApplyWct(woc, snap.token, targetBounds, false)) {
                sleepQuietly(120L);
                TaskSnapshot check = findTaskById(queryTasksOnDisplay(atm, displayId), snap.taskId, displayId);
                if (check != null && check.windowingMode == WINDOWING_MODE_FREEFORM
                        && !isFullDisplayBounds(check.bounds, displayW, displayH)) {
                    return "wct_apply";
                }
            }

            // 3. Path B: Shell-Transition-aware WCT via IWindowOrganizerController.startNewTransition
            if (tryApplyWct(woc, snap.token, targetBounds, true)) {
                sleepQuietly(150L);
                TaskSnapshot check = findTaskById(queryTasksOnDisplay(atm, displayId), snap.taskId, displayId);
                if (check != null && check.windowingMode == WINDOWING_MODE_FREEFORM
                        && !isFullDisplayBounds(check.bounds, displayW, displayH)) {
                    return "wct_transition";
                }
            }
        }

        // 4. Path C: Direct IActivityTaskManager fallback (setTaskWindowingMode + resizeTask)
        boolean legacyOk = tryLegacyAtmConvert(atm, snap.taskId, targetBounds);
        if (legacyOk) {
            return "atm_legacy";
        }
        return "attempted_none_confirmed";
    }

    private static void trySetTaskResizeable(Object atm, int taskId) {
        try {
            Method m = atm.getClass().getMethod("setTaskResizeable", int.class, int.class);
            try {
                m.invoke(atm, taskId, RESIZEABLE_MODE_USER_FORCED);
            } catch (Throwable ignored) {
                m.invoke(atm, taskId, RESIZEABLE_MODE_RESIZEABLE);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean tryApplyWct(Object woc, Object token, Rect bounds, boolean useTransition) {
        try {
            Class<?> wctClass = Class.forName("android.window.WindowContainerTransaction");
            Class<?> tokenClass = Class.forName("android.window.WindowContainerToken");
            Object wct = wctClass.getDeclaredConstructor().newInstance();

            Method setWinMode = wctClass.getMethod("setWindowingMode", tokenClass, int.class);
            setWinMode.invoke(wct, token, WINDOWING_MODE_FREEFORM);

            try {
                Method setActMode = wctClass.getMethod("setActivityWindowingMode", tokenClass, int.class);
                setActMode.invoke(wct, token, WINDOWING_MODE_UNDEFINED);
            } catch (Throwable ignored) {
            }

            Method setBounds = wctClass.getMethod("setBounds", tokenClass, Rect.class);
            setBounds.invoke(wct, token, bounds);

            if (!useTransition) {
                Method apply = woc.getClass().getMethod("applyTransaction", wctClass);
                apply.invoke(woc, wct);
                return true;
            } else {
                Method startNew = woc.getClass().getMethod("startNewTransition", int.class, wctClass);
                startNew.invoke(woc, TRANSIT_CHANGE, wct);
                return true;
            }
        } catch (Throwable t) {
            emit("WARN|wct(" + (useTransition ? "trans" : "apply") + "):" + unwrapMessage(t));
            return false;
        }
    }

    private static boolean tryLegacyAtmConvert(Object atm, int taskId, Rect bounds) {
        boolean any = false;
        try {
            Method setMode = atm.getClass().getMethod("setTaskWindowingMode", int.class, int.class, boolean.class);
            setMode.invoke(atm, taskId, WINDOWING_MODE_FREEFORM, true);
            any = true;
        } catch (Throwable ignored) {
        }
        try {
            Method resize = atm.getClass().getMethod("resizeTask", int.class, Rect.class, int.class);
            resize.invoke(atm, taskId, bounds, RESIZE_MODE_USER);
            any = true;
        } catch (Throwable t) {
            emit("WARN|resizeTask:" + unwrapMessage(t));
        }
        return any;
    }

    private static void applyDisplayWindowingMode(Object wm, int displayId, int mode) {
        try {
            Method setMode = wm.getClass().getMethod("setWindowingMode", int.class, int.class);
            setMode.invoke(wm, displayId, mode);
            int actual = -1;
            try {
                Method getMode = wm.getClass().getMethod("getWindowingMode", int.class);
                Object res = getMode.invoke(wm, displayId);
                if (res instanceof Integer) actual = (Integer) res;
            } catch (Throwable ignored) {
            }
            emit("DISPLAY|id=" + displayId + "|requested=" + mode + "|actual=" + actual);
        } catch (Throwable t) {
            emit("WARN|setDisplayWindowingMode:" + unwrapMessage(t));
        }
    }

    private static int[] queryDisplaySize(Object dm, int displayId) {
        try {
            Method getInfo = dm.getClass().getMethod("getDisplayInfo", int.class);
            Object info = getInfo.invoke(dm, displayId);
            if (info == null) return null;
            int w = readIntField(info, "logicalWidth", 0);
            int h = readIntField(info, "logicalHeight", 0);
            return new int[]{w, h};
        } catch (Throwable t) {
            // If reflection fails, assume display still exists rather than exiting prematurely
            return new int[]{0, 0};
        }
    }

    private static List<?> queryTasksOnDisplay(Object atm, int displayId) {
        try {
            Method m = atm.getClass().getMethod("getAllRootTaskInfosOnDisplay", int.class);
            Object res = m.invoke(atm, displayId);
            if (res instanceof List<?>) {
                return (List<?>) res;
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = atm.getClass().getMethod("getTasks", int.class, boolean.class, boolean.class, int.class);
            Object res = m.invoke(atm, 24, false, false, displayId);
            if (res instanceof List<?>) {
                return (List<?>) res;
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = atm.getClass().getMethod("getAllRootTaskInfos");
            Object res = m.invoke(atm);
            if (res instanceof List<?>) {
                return (List<?>) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static TaskSnapshot findTaskById(List<?> tasks, int targetTaskId, int displayId) {
        if (tasks == null) return null;
        for (Object obj : tasks) {
            TaskSnapshot snap = inspectTask(obj, displayId);
            if (snap != null && snap.taskId == targetTaskId) {
                return snap;
            }
        }
        return null;
    }

    private static TaskSnapshot inspectTask(Object taskObj, int expectedDisplayId) {
        if (taskObj == null) return null;
        int taskId = readIntField(taskObj, "taskId", -1);
        if (taskId <= 0) return null;

        int taskDisplayId = readIntField(taskObj, "displayId", expectedDisplayId);
        if (taskDisplayId != expectedDisplayId) return null;

        boolean visible = readBooleanFieldOrMethod(taskObj, "isVisible", "visible", true);
        Object token = readField(taskObj, "token");
        Configuration cfg = (Configuration) readField(taskObj, "configuration");

        int winMode = WINDOWING_MODE_UNDEFINED;
        int actType = ACTIVITY_TYPE_UNDEFINED;
        Rect bounds = null;

        if (cfg != null) {
            Object winCfg = readField(cfg, "windowConfiguration");
            if (winCfg != null) {
                winMode = invokeIntNoArg(winCfg, "getWindowingMode", WINDOWING_MODE_UNDEFINED);
                actType = invokeIntNoArg(winCfg, "getActivityType", ACTIVITY_TYPE_UNDEFINED);
                Object b = invokeNoArg(winCfg, "getBounds");
                if (b instanceof Rect) {
                    bounds = new Rect((Rect) b);
                }
            }
        }

        if (actType == ACTIVITY_TYPE_UNDEFINED) {
            actType = readIntField(taskObj, "topActivityType", ACTIVITY_TYPE_UNDEFINED);
        }

        String pkg = null;
        Object topComp = readField(taskObj, "topActivity");
        if (topComp instanceof ComponentName) {
            pkg = ((ComponentName) topComp).getPackageName();
        }
        if (pkg == null) {
            Object baseComp = readField(taskObj, "baseActivity");
            if (baseComp instanceof ComponentName) {
                pkg = ((ComponentName) baseComp).getPackageName();
            }
        }
        if (pkg == null) {
            Object realComp = readField(taskObj, "realActivity");
            if (realComp instanceof ComponentName) {
                pkg = ((ComponentName) realComp).getPackageName();
            }
        }

        return new TaskSnapshot(taskId, visible, winMode, actType, pkg, token, bounds);
    }

    private static Object obtainWindowOrganizerController(Object atm) {
        if (atm == null) return null;
        try {
            Method m = atm.getClass().getMethod("getWindowOrganizerController");
            return m.invoke(atm);
        } catch (Throwable t) {
            emit("WARN|getWindowOrganizerController:" + unwrapMessage(t));
            return null;
        }
    }

    @SuppressLint("PrivateApi")
    private static Object getSystemInterface(String serviceName, String interfaceName) {
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, serviceName);
            if (binder == null) return null;
            Class<?> stubClass = Class.forName(interfaceName + "$Stub");
            Method asInterface = stubClass.getMethod("asInterface", IBinder.class);
            return asInterface.invoke(null, binder);
        } catch (Throwable t) {
            emit("WARN|service(" + serviceName + "):" + unwrapMessage(t));
            return null;
        }
    }

    private static void tryExemptHiddenApis() {
        try {
            Class<?> vmRuntimeClass = Class.forName("dalvik.system.VMRuntime");
            Method getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime");
            Object vmRuntime = getRuntime.invoke(null);
            Method setExemptions = vmRuntimeClass.getDeclaredMethod("setHiddenApiExemptions", String[].class);
            setExemptions.invoke(vmRuntime, (Object) new String[]{"L"});
        } catch (Throwable ignored) {
        }
    }

    private static Object readField(Object obj, String fieldName) {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static int readIntField(Object obj, String fieldName, int fallback) {
        Object val = readField(obj, fieldName);
        return (val instanceof Integer) ? (Integer) val : fallback;
    }

    private static boolean readBooleanFieldOrMethod(Object obj, String field1, String field2, boolean fallback) {
        Object v1 = readField(obj, field1);
        if (v1 instanceof Boolean) return (Boolean) v1;
        Object v2 = readField(obj, field2);
        if (v2 instanceof Boolean) return (Boolean) v2;
        try {
            Method m = obj.getClass().getMethod("isVisible");
            Object res = m.invoke(obj);
            if (res instanceof Boolean) return (Boolean) res;
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private static Object invokeNoArg(Object obj, String methodName) {
        try {
            Method m = obj.getClass().getMethod(methodName);
            return m.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int invokeIntNoArg(Object obj, String methodName, int fallback) {
        Object res = invokeNoArg(obj, methodName);
        return (res instanceof Integer) ? (Integer) res : fallback;
    }

    private static String unwrapMessage(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ":" + cause.getMessage();
    }

    private static String rectToStr(Rect r) {
        if (r == null) return "null";
        return r.left + "," + r.top + "," + r.right + "," + r.bottom;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static synchronized void emit(String msg) {
        System.out.println("DEXWIN|" + msg);
        System.out.flush();
    }

    private static final class TaskSnapshot {
        final int taskId;
        final boolean visible;
        final int windowingMode;
        final int activityType;
        final String packageName;
        final Object token;
        final Rect bounds;

        TaskSnapshot(int taskId, boolean visible, int windowingMode, int activityType,
                     String packageName, Object token, Rect bounds) {
            this.taskId = taskId;
            this.visible = visible;
            this.windowingMode = windowingMode;
            this.activityType = activityType;
            this.packageName = packageName;
            this.token = token;
            this.bounds = bounds;
        }
    }
}
