package com.foldlink.agent;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Looper;
import android.os.Process;
import android.util.Base64;
import android.util.DisplayMetrics;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Transient ADB helper executed via app_process (leaves nothing installed on the phone).
 * Replicates scrcpy v5.0.1's exact ActivityThread + ActivityThreadInternal + ConfigurationController
 * + FakeContext bootstrap for Android 10–17 including Samsung One UI 9 (Galaxy Z Fold 8).
 *
 * Outputs PTY-safe ASCII lines:
 *   FLIC1|<isSystem>|<packageName>|<b64Label>|<b64Png>
 */
public final class AppCatalogAgent {

    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final int ICON_SIZE_PX = 84;

    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public AttributionSource getAttributionSource() {
            if (Build.VERSION.SDK_INT >= 31) {
                return new AttributionSource.Builder(Process.SHELL_UID)
                        .setPackageName(SHELL_PACKAGE)
                        .build();
            }
            return super.getAttributionSource();
        }

        @SuppressWarnings("unused")
        public int getDeviceId() {
            return 0;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }

    @SuppressLint("QueryPermissionsNeeded")
    public static void main(String[] args) {
        try {
            boolean includeIcons = true;
            for (String arg : args) {
                if ("--no-icons".equals(arg)) {
                    includeIcons = false;
                }
            }

            Context ctx = obtainShellContext();
            PackageManager pm = ctx.getPackageManager();

            Map<String, ApplicationInfo> launchableApps = new LinkedHashMap<>();
            Map<String, ResolveInfo> resolveMap = new LinkedHashMap<>();

            // 1. Primary: exact scrcpy Device.getLaunchableApps() approach (proven on Z Fold 8!)
            try {
                List<ApplicationInfo> installed = pm.getInstalledApplications(PackageManager.GET_META_DATA);
                if (installed != null) {
                    for (ApplicationInfo ai : installed) {
                        if (ai == null || !ai.enabled || ai.packageName == null) continue;
                        Intent launch = pm.getLaunchIntentForPackage(ai.packageName);
                        if (launch != null) {
                            launchableApps.put(ai.packageName, ai);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            // 2. Supplement with queryIntentActivities for launcher-specific labels & icons
            try {
                Intent mainIntent = new Intent(Intent.ACTION_MAIN);
                mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> resolved = pm.queryIntentActivities(mainIntent, 0);
                if (resolved != null) {
                    for (ResolveInfo ri : resolved) {
                        if (ri == null || ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null) continue;
                        if (!resolveMap.containsKey(pkg)) {
                            resolveMap.put(pkg, ri);
                        }
                        if (!launchableApps.containsKey(pkg) && ri.activityInfo.applicationInfo != null) {
                            launchableApps.put(pkg, ri.activityInfo.applicationInfo);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
            ByteArrayOutputStream pngBuf = new ByteArrayOutputStream(8192);
            Bitmap bmp = null;
            Canvas canvas = null;
            try {
                bmp = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888);
                canvas = new Canvas(bmp);
            } catch (Throwable t) {
                writer.write("FLIC_WARN:BitmapCreate:" + t.getClass().getSimpleName() + ":" + t.getMessage());
                writer.newLine();
            }

            for (Map.Entry<String, ApplicationInfo> entry : launchableApps.entrySet()) {
                String pkg = entry.getKey();
                ApplicationInfo ai = entry.getValue();
                ResolveInfo ri = resolveMap.get(pkg);

                String label = loadSafeLabel(pm, ai, ri, pkg);
                boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                        && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;

                String iconB64 = "";
                if (includeIcons) {
                    byte[] iconPng = null;
                    if (bmp != null && canvas != null) {
                        iconPng = renderDrawableToPng(pm, ai, ri, bmp, canvas, pngBuf);
                    }
                    if (iconPng == null || iconPng.length == 0) {
                        iconPng = extractRawPngFromApk(ai);
                    }
                    if (iconPng != null && iconPng.length > 0) {
                        iconB64 = Base64.encodeToString(iconPng, Base64.NO_WRAP);
                    }
                }

                String labelB64 = Base64.encodeToString(label.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                writer.write("FLIC1|");
                writer.write(isSystem ? "1" : "0");
                writer.write('|');
                writer.write(pkg);
                writer.write('|');
                writer.write(labelB64);
                writer.write('|');
                writer.write(iconB64);
                writer.newLine();
            }

            writer.write("FLIC_END");
            writer.newLine();
            writer.flush();
            if (bmp != null) bmp.recycle();
        } catch (Throwable t) {
            System.out.println("FLIC_ERR:" + t.getClass().getSimpleName() + ":" + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(1);
        }
        System.exit(0);
    }

    private static byte[] renderDrawableToPng(
            PackageManager pm,
            ApplicationInfo ai,
            ResolveInfo ri,
            Bitmap bmp,
            Canvas canvas,
            ByteArrayOutputStream pngBuf
    ) {
        Drawable drawable = loadSafeIconDrawable(pm, ai, ri);
        if (drawable == null) return null;
        try {
            bmp.eraseColor(0);
            if (Build.VERSION.SDK_INT >= 26 && drawable instanceof AdaptiveIconDrawable) {
                AdaptiveIconDrawable aid = (AdaptiveIconDrawable) drawable;
                Drawable bg = aid.getBackground();
                Drawable fg = aid.getForeground();
                // Adaptive icons have a 108dp full canvas with 72dp visible center; inset cleanly
                int pad = -ICON_SIZE_PX / 6;
                if (bg != null) {
                    bg.setBounds(pad, pad, ICON_SIZE_PX - pad, ICON_SIZE_PX - pad);
                    bg.draw(canvas);
                }
                if (fg != null) {
                    fg.setBounds(pad, pad, ICON_SIZE_PX - pad, ICON_SIZE_PX - pad);
                    fg.draw(canvas);
                }
            } else {
                drawable.setBounds(0, 0, ICON_SIZE_PX, ICON_SIZE_PX);
                drawable.draw(canvas);
            }
            pngBuf.reset();
            if (bmp.compress(Bitmap.CompressFormat.PNG, 90, pngBuf)) {
                return pngBuf.toByteArray();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Drawable loadSafeIconDrawable(PackageManager pm, ApplicationInfo ai, ResolveInfo ri) {
        // Path 1: Direct APK Resources lookup (bypasses Samsung semGetApplicationIconForIconTray!)
        try {
            int iconRes = 0;
            if (ri != null && ri.activityInfo != null && ri.activityInfo.icon != 0) {
                iconRes = ri.activityInfo.icon;
            } else if (ai.icon != 0) {
                iconRes = ai.icon;
            }
            if (iconRes != 0) {
                Resources res = pm.getResourcesForApplication(ai);
                if (res != null) {
                    Drawable d = res.getDrawableForDensity(iconRes, DisplayMetrics.DENSITY_XXHIGH, null);
                    if (d != null) return d;
                }
            }
        } catch (Throwable ignored) {
        }

        // Path 2: Unbadged icon
        try {
            Drawable d = ai.loadUnbadgedIcon(pm);
            if (d != null) return d;
        } catch (Throwable ignored) {
        }

        // Path 3: PackageManager standard icon
        try {
            Drawable d = pm.getApplicationIcon(ai);
            if (d != null) return d;
        } catch (Throwable ignored) {
        }

        // Path 4: ResolveInfo icon
        if (ri != null) {
            try {
                Drawable d = ri.loadIcon(pm);
                if (d != null) return d;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * Pure-Java APK zip fallback if Drawable rendering fails for any app:
     * picks the highest-density ic_launcher PNG/WebP straight out of base.apk.
     */
    private static byte[] extractRawPngFromApk(ApplicationInfo ai) {
        if (ai.sourceDir == null || ai.sourceDir.isEmpty()) return null;
        try (ZipFile zip = new ZipFile(ai.sourceDir)) {
            ZipEntry best = null;
            int bestScore = -1;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.startsWith("res/") || !(name.endsWith(".png") || name.endsWith(".webp"))) continue;
                String lower = name.toLowerCase();
                if (!lower.contains("ic_launcher") && !lower.contains("app_icon")) continue;
                if (lower.contains("foreground") || lower.contains("background") || lower.contains("monochrome")) continue;

                int score = 10;
                if (lower.contains("round")) score += 5;
                if (lower.contains("xxxhdpi")) score += 40;
                else if (lower.contains("xxhdpi")) score += 35;
                else if (lower.contains("xhdpi")) score += 30;
                else if (lower.contains("hdpi")) score += 20;
                if (lower.endsWith(".png")) score += 4;
                if (e.getSize() > 0 && e.getSize() < 120_000 && score > bestScore) {
                    bestScore = score;
                    best = e;
                }
            }
            if (best != null) {
                try (InputStream is = zip.getInputStream(best)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    return out.toByteArray();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String loadSafeLabel(PackageManager pm, ApplicationInfo ai, ResolveInfo ri, String pkg) {
        try {
            CharSequence cs = pm.getApplicationLabel(ai);
            if (cs != null && cs.length() > 0) {
                String s = cs.toString().trim();
                if (!s.isEmpty() && !s.equals(pkg)) return s;
            }
        } catch (Throwable ignored) {
        }
        if (ri != null) {
            try {
                CharSequence cs = ri.loadLabel(pm);
                if (cs != null && cs.length() > 0) {
                    String s = cs.toString().trim();
                    if (!s.isEmpty()) return s;
                }
            } catch (Throwable ignored) {
            }
        }
        return pkg;
    }

    @SuppressLint("PrivateApi,DiscouragedPrivateApi")
    private static Context obtainShellContext() throws Exception {
        if (Looper.getMainLooper() == null) {
            Looper.prepare();
            try {
                Field mainField = Looper.class.getDeclaredField("sMainLooper");
                mainField.setAccessible(true);
                mainField.set(null, Looper.myLooper());
            } catch (Throwable ignored) {
            }
        }

        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = atClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object at = ctor.newInstance();

        try {
            Field currentField = atClass.getDeclaredField("sCurrentActivityThread");
            currentField.setAccessible(true);
            currentField.set(null, at);
        } catch (Throwable ignored) {
        }

        try {
            Field sysField = atClass.getDeclaredField("mSystemThread");
            sysField.setAccessible(true);
            sysField.setBoolean(at, true);
        } catch (Throwable ignored) {
        }

        // Exact scrcpy v5.0.1 ConfigurationController bootstrap (ActivityThreadInternal on Android 12–17 / Samsung One UI!)
        if (Build.VERSION.SDK_INT >= 31) {
            fillConfigurationController(atClass, at);
        }

        // Populate mBoundApplication with com.android.shell
        try {
            Class<?> abdClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> abdCtor = abdClass.getDeclaredConstructor();
            abdCtor.setAccessible(true);
            Object abd = abdCtor.newInstance();
            ApplicationInfo appInfo = new ApplicationInfo();
            appInfo.packageName = SHELL_PACKAGE;
            Field appInfoField = abdClass.getDeclaredField("appInfo");
            appInfoField.setAccessible(true);
            appInfoField.set(abd, appInfo);
            Field boundField = atClass.getDeclaredField("mBoundApplication");
            boundField.setAccessible(true);
            boundField.set(at, abd);
        } catch (Throwable ignored) {
        }

        Method getSystemContext = atClass.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        Context sysCtx = (Context) getSystemContext.invoke(at);
        ShellContext shellCtx = new ShellContext(sysCtx);

        try {
            Application app = Instrumentation.newApplication(Application.class, shellCtx);
            Field initAppField = atClass.getDeclaredField("mInitialApplication");
            initAppField.setAccessible(true);
            initAppField.set(at, app);
        } catch (Throwable ignored) {
        }

        return shellCtx;
    }

    private static void fillConfigurationController(Class<?> atClass, Object at) {
        String[] paramClassNames = {
                "android.app.ActivityThreadInternal",
                "android.app.ClientTransactionHandler"
        };
        for (String paramName : paramClassNames) {
            try {
                Class<?> ccClass = Class.forName("android.app.ConfigurationController");
                Class<?> paramClass = Class.forName(paramName);
                Constructor<?> ccCtor = ccClass.getDeclaredConstructor(paramClass);
                ccCtor.setAccessible(true);
                Object cc = ccCtor.newInstance(at);
                Field ccField = atClass.getDeclaredField("mConfigurationController");
                ccField.setAccessible(true);
                ccField.set(at, cc);
                return;
            } catch (Throwable ignored) {
            }
        }
    }
}
