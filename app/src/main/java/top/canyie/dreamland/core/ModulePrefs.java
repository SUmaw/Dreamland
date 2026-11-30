package top.canyie.dreamland.core;

import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Member;
import java.lang.reflect.Method;

import de.robv.android.xposed.XSharedPreferences;
import top.canyie.dreamland.ipc.IDreamlandManager;
import top.canyie.dreamland.utils.IOUtils;
import top.canyie.pine.Pine;
import top.canyie.pine.callback.MethodHook;

/**
 * "New XSharedPreferences" for Dreamland.
 *
 * <p>Layout (same idea as LSPosed): {@code <root>/prefs[<userId>]/<module package>/<name>.xml}
 * <ul>
 *   <li>{@code <root>} is a random {@code /data/misc/<uuid>} dir, created at boot by post-fs-data.sh,
 *       owned by system, mode 0711, labeled {@code magisk_file} (which Magisk lets every domain use).
 *       Its path is stored in {@code /data/misc/dreamland/prefs_root} and handed out over binder only to
 *       processes Dreamland hooks.</li>
 *   <li>{@code prefs[<userId>]/<module>} is created (0711) by {@link top.canyie.dreamland.ipc.DreamlandManagerService}
 *       for every enabled module, and chown'ed to the module's uid by the zygote side right before
 *       the module's process is specialized.</li>
 *   <li>In the module's own process, {@code ContextImpl#getPreferencesDir()} is redirected there and
 *       preferences are always written world-readable, so the UI needs no changes at all
 *       ({@code MODE_WORLD_READABLE} works on Android 7+ too).</li>
 *   <li>{@link XSharedPreferences} in hooked processes (incl. system_server) reads the new location.</li>
 * </ul>
 */
public final class ModulePrefs {
    private static final String TAG = "Dreamland";
    private static final int PER_USER_RANGE = 100000;
    @SuppressWarnings("deprecation")
    private static final int MODE_WORLD_READABLE = android.content.Context.MODE_WORLD_READABLE;

    private static final Object sLock = new Object();
    private static boolean sRootQueried;
    private static String sRoot;
    private static boolean sLocatorInstalled;
    private static boolean sRedirected;

    private ModulePrefs() {
    }

    // ---- helpers shared with DreamlandManagerService ----

    public static boolean isValidPackageName(String name) {
        if (name == null) return false;
        int len = name.length();
        if (len == 0 || len > 255 || name.charAt(0) == '.') return false;
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_'))
                return false;
        }
        return true;
    }

    /** The root must be exactly one level below /data/misc (keep in sync with module_prefs.cpp). */
    public static boolean isValidRoot(String root) {
        final String prefix = "/data/misc/";
        if (root == null || !root.startsWith(prefix) || root.length() == prefix.length()) return false;
        String name = root.substring(prefix.length());
        return name.indexOf('/') < 0 && !name.equals(".") && !name.equals("..");
    }

    public static File userPrefsDir(String root, int userId) {
        return new File(root, userId == 0 ? "prefs" : "prefs" + userId);
    }

    public static File moduleDir(String root, int userId, String packageName) {
        return new File(userPrefsDir(root, userId), packageName);
    }

    private static String getRoot(IDreamlandManager dm) {
        synchronized (sLock) {
            if (!sRootQueried) {
                sRootQueried = true;
                try {
                    String root = dm.getPrefsRoot();
                    sRoot = isValidRoot(root) ? root : null;
                } catch (Throwable e) {
                    // Old service (Dreamland updated without reboot) or a remote failure: stay on legacy behaviour
                    Log.w(TAG, "Cannot query preferences root, new XSharedPreferences disabled", e);
                }
            }
            return sRoot;
        }
    }

    // ---- reader side: every process where modules are loaded ----

    public static void ensureLocator(IDreamlandManager dm) {
        final String root = getRoot(dm);
        if (root == null) return;
        synchronized (sLock) {
            if (sLocatorInstalled) return;
            sLocatorInstalled = true;
        }
        final int userId = Process.myUid() / PER_USER_RANGE;
        XSharedPreferences.setPrefsLocator((packageName, prefFileName) -> {
            if (!isValidPackageName(packageName) || prefFileName == null || prefFileName.indexOf('/') >= 0)
                return null;
            File dir = moduleDir(root, userId, packageName);
            File file = new File(dir, prefFileName + ".xml");
            if (file.exists()) return file;
            if (!dir.isDirectory()) return null; // Not managed by us, use the classic path
            // Managed module that hasn't run since the redirection was set up: keep reading the old
            // file while it is still readable (e.g. Android 5/6 with MODE_WORLD_READABLE).
            File legacy = new File(Environment.getDataDirectory(),
                    "data/" + packageName + "/shared_prefs/" + prefFileName + ".xml");
            return legacy.canRead() ? null : file;
        });
    }

    // ---- writer side: the module's own process ----

    public static void onAppProcess(IDreamlandManager dm, String packageName, ApplicationInfo appInfo) {
        if (appInfo == null || !isValidPackageName(packageName)) return;
        final int uid = Process.myUid();
        if (appInfo.uid != uid) return;
        final String root = getRoot(dm);
        if (root == null) return;
        File dir = moduleDir(root, uid / PER_USER_RANGE, packageName);
        StructStat st;
        try {
            st = Os.stat(dir.getPath());
        } catch (ErrnoException e) {
            return; // ENOENT: not an enabled module
        }
        if (!OsConstants.S_ISDIR(st.st_mode)) return;
        if (st.st_uid != uid) {
            Log.w(TAG, "Preferences dir of " + packageName + " is owned by uid " + st.st_uid
                    + " instead of " + uid + ", keeping legacy preferences. Force-stop the app and try again.");
            return;
        }
        synchronized (sLock) {
            if (sRedirected) return;
            if (!redirect(dir)) return;
            sRedirected = true;
        }
        if (appInfo.dataDir != null)
            migrateLegacyPrefs(new File(appInfo.dataDir, "shared_prefs"), dir);
        Log.i(TAG, "Preferences of module " + packageName + " are stored in the shared location");
    }

    private static boolean redirect(final File dir) {
        final Class<?> contextImpl;
        final Method getPreferencesDir;
        try {
            contextImpl = Class.forName("android.app.ContextImpl");
            getPreferencesDir = contextImpl.getDeclaredMethod("getPreferencesDir");
        } catch (ReflectiveOperationException e) {
            Log.e(TAG, "ContextImpl#getPreferencesDir not found, cannot redirect module preferences", e);
            return false;
        }

        // Callers may have getPreferencesDir() inlined in their AOT code, run them in the interpreter.
        deoptimize(contextImpl, "getSharedPrefsFile", String.class);          // 5.0 - 6.0
        deoptimize(contextImpl, "getSharedPreferencesPath", String.class);    // 7.0+
        deoptimize(contextImpl, "getSharedPreferences", String.class, int.class);
        deoptimize(contextImpl, "deleteSharedPreferences", String.class);
        deoptimize(contextImpl, "moveSharedPreferencesFrom", android.content.Context.class, String.class);

        try {
            Pine.hook(getPreferencesDir, new MethodHook() {
                @Override public void beforeCall(Pine.CallFrame callFrame) {
                    callFrame.setResult(dir);
                }
            });
        } catch (Throwable e) {
            Log.e(TAG, "Failed to hook getPreferencesDir", e);
            return false;
        }

        // Android 7.0+ throws SecurityException for MODE_WORLD_READABLE (targetSdk >= 24). Let it through,
        // the other checks (e.g. MODE_WORLD_WRITEABLE) still apply.
        boolean worldReadableAllowed = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                Pine.hook(contextImpl.getDeclaredMethod("checkMode", int.class), new MethodHook() {
                    @Override public void beforeCall(Pine.CallFrame callFrame) {
                        callFrame.args[0] = (int) callFrame.args[0] & ~MODE_WORLD_READABLE;
                    }
                });
            } catch (Throwable e) {
                Log.w(TAG, "Failed to hook checkMode, module must not use MODE_WORLD_READABLE", e);
                worldReadableAllowed = false;
            }
        }

        // Always write module preferences world-readable (only Dreamland-hooked processes know the path),
        // so modules that use MODE_PRIVATE and chmod the old file by hand keep working.
        if (worldReadableAllowed) {
            try {
                Pine.hook(contextImpl.getDeclaredMethod("getSharedPreferences", String.class, int.class),
                        new MethodHook() {
                            @Override public void beforeCall(Pine.CallFrame callFrame) {
                                callFrame.args[1] = (int) callFrame.args[1] | MODE_WORLD_READABLE;
                            }
                        });
            } catch (Throwable e) {
                Log.w(TAG, "Failed to hook getSharedPreferences, module must use MODE_WORLD_READABLE itself", e);
            }
        }
        return true;
    }

    private static void deoptimize(Class<?> c, String name, Class<?>... params) {
        Member m;
        try {
            m = c.getDeclaredMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            return;
        }
        try {
            Pine.decompile(m, true);
        } catch (Throwable e) {
            Log.w(TAG, "Failed to deoptimize " + m, e);
        }
    }

    /** Copy the existing preferences over once, so enabling this doesn't reset module settings. */
    private static void migrateLegacyPrefs(File legacyDir, File dir) {
        String[] current = dir.list();
        if (current != null) {
            for (String name : current) {
                if (name.endsWith(".xml") || name.endsWith(".xml.bak")) return; // Already in use
            }
        }
        File[] legacy = legacyDir.listFiles();
        if (legacy == null) return;
        for (File file : legacy) {
            String name = file.getName();
            if (!name.endsWith(".xml") || !file.isFile()) continue;
            // A leftover .bak means the last write didn't finish; SharedPreferencesImpl would use it
            File backup = new File(file.getPath() + ".bak");
            File source = backup.isFile() ? backup : file;
            File target = new File(dir, name);
            try {
                copy(source, target);
                Os.chmod(target.getPath(), 0664);
            } catch (IOException | ErrnoException e) {
                Log.w(TAG, "Failed to migrate " + file, e);
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
        }
    }

    private static void copy(File from, File to) throws IOException {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(from);
            out = new FileOutputStream(to);
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            out.flush();
        } finally {
            IOUtils.closeQuietly(in);
            IOUtils.closeQuietly(out);
        }
    }
}
