package top.canyie.dreamland.ipc;

import android.content.pm.ApplicationInfo;
import android.content.pm.IPackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandleHidden;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.util.LruCache;

import top.canyie.dreamland.core.AppManager;
import top.canyie.dreamland.core.Dreamland;
import top.canyie.dreamland.core.ModuleManager;
import top.canyie.dreamland.core.ModulePrefs;
import top.canyie.dreamland.utils.AppConstants;
import top.canyie.dreamland.utils.BuildUtils;
import top.canyie.dreamland.utils.DLog;
import top.canyie.dreamland.utils.IOUtils;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static android.os.Process.ROOT_UID;
import static android.os.Process.SHELL_UID;
import static android.os.Process.SYSTEM_UID;

/**
 * @author canyie
 */
public final class DreamlandManagerService extends IDreamlandManager.Stub {
    private static final String TAG = "DreamlandManagerService";
    private static final String SAFE_MODE_FILENAME = "safemode";
    private static final String GLOBAL_MODE_FILENAME = "global_mode";
    private static final String ENABLE_RESOURCES_FILENAME = "enable_resources";

    /** Skip other packages in system server */
    private static final String SKIP_SYSTEM_SERVER = "skip_system_server";

    /** Path of the shared module preferences dir, written by post-fs-data.sh */
    private static final String PREFS_ROOT_FILENAME = "prefs_root";
    /** If this file exists, module preferences are not redirected (old XSharedPreferences behaviour) */
    private static final String LEGACY_XSP_FILENAME = "legacy_xsharedprefs";

    private static DreamlandManagerService instance;

    private boolean mSafeModeEnabled;
    private boolean mGlobalModeEnabled;
    private boolean mResourcesHookEnabled;
    private boolean mSkipSystemServer;
    private volatile String mPrefsRoot;

    private IPackageManager pm;
    private final AppManager mAppManager;
    private final ModuleManager mModuleManager;

    private volatile String[] mEnabledAppCache;
    private final LruCache<String, ModuleInfo[]> mEnabledModuleCache = new LruCache<>(128) {
        @Override protected ModuleInfo[] create(String key) {
            HashSet<ModuleInfo> set = new HashSet<>();
            mModuleManager.getScopeFor(key, set);
            return set.toArray(new ModuleInfo[set.size()]);
        }
    };
    private volatile String[] mAllEnabledModuleCache;

    private final LruCache<Integer, String[]> mAppUidMap = new LruCache<>(128) {
        @Override protected String[] create(Integer key) {
            try {
                return pm.getPackagesForUid(key);
            } catch (RemoteException e) {
                // should never happen, we run in the same process as PMS
                Log.e(TAG, "getPackagesForUid failed", e);
                return null;
            }
        }
    };

    private boolean cannotHookSystemServer = true;

    private DreamlandManagerService() {
        instance = this;
        mModuleManager = new ModuleManager();
        mModuleManager.loadFromDisk();
        mAppManager = new AppManager();
        mAppManager.loadFromDisk();
        mSafeModeEnabled = enabled(SAFE_MODE_FILENAME);
        mGlobalModeEnabled = enabled(GLOBAL_MODE_FILENAME);
        mResourcesHookEnabled = enabled(ENABLE_RESOURCES_FILENAME);
        mSkipSystemServer = enabled(SKIP_SYSTEM_SERVER);
        fixStaleModulePaths();
        loadPrefsRoot();
        ensureModulePrefsDirs(mModuleManager.getAllEnabled());
    }

    public static DreamlandManagerService start() {
        return new DreamlandManagerService();
    }

    public static DreamlandManagerService getInstance() {
        return instance;
    }

    public ModuleManager getModuleManager() {
        return mModuleManager;
    }

    public void setPackageManager(IBinder service) {
        pm = IPackageManager.Stub.asInterface(service);
    }

    public String getModulePath(ApplicationInfo appInfo) throws RemoteException {
        if (appInfo == null) return null;
        String[] splitSourceDirs = appInfo.splitSourceDirs;
        if (splitSourceDirs != null)
            for (String apk : splitSourceDirs)
                if (ModuleManager.isModuleValid(apk))
                    return apk;
        return appInfo.sourceDir;
    }

    public void onSystemServerHookCalled() {
        cannotHookSystemServer = false;
    }

    public boolean hookLoadPackageInSystemServer() {
        if (mSafeModeEnabled) return false;
        if (mGlobalModeEnabled) return true;
        if (mSkipSystemServer) return false;
        if (mAppManager.getAllEnabled().isEmpty()) {
            mSkipSystemServer = true;
            touch(SKIP_SYSTEM_SERVER, true);
            return false;
        }
        return true;
    }

    @Override public int getVersion() {
        return Dreamland.VERSION;
    }

    @Override public boolean isEnabledFor() {
        String[] packages = getPackagesForCallingUid();
        if (packages != null && packages.length == 1) {
            // Dreamland manager should never use sharedUserId.
            String calling = packages[0];
            if (Dreamland.MANAGER_PACKAGE_NAME.equals(calling)) {
                return true;
            }
        }

        if (mSafeModeEnabled) return false;
        if (mGlobalModeEnabled) return true;
        if (packages == null) return false;
        boolean prefsRedirect = mPrefsRoot != null;
        for (String app : packages) {
            if (mAppManager.isEnabled(app))
                return true;
            // Enabled modules need us in their own process, to keep their preferences readable
            if (prefsRedirect && mModuleManager.isModuleEnabled(app))
                return true;
        }
        return false;
    }

    public boolean isEnabledForSystemServer() {
        if (mSafeModeEnabled) return false;
        if (mGlobalModeEnabled) return true;
        return mAppManager.isEnabled(AppConstants.ANDROID);
    }

    @Override public String[] getEnabledApps() throws RemoteException {
        enforceManagerOrEnabledModule("getEnabledApps");
        String[] enabled = mEnabledAppCache;
        if (enabled == null) {
            synchronized (mAppManager) {
                if (mEnabledAppCache == null) {
                    Set<String> enabledSet = mAppManager.getAllEnabled();
                    mEnabledAppCache = enabled = enabledSet.toArray(new String[enabledSet.size()]);
                } else {
                    enabled = mEnabledAppCache;
                }
            }
        }
        return enabled;
    }

    @Override
    public void setAppEnabled(String packageName, boolean enabled) throws RemoteException {
        enforceManager("setAppEnabled");
        mAppManager.setEnabled(packageName, enabled);
        mEnabledAppCache = null;

        if (AppConstants.ANDROID.equals(packageName)) return; // system server itself
        int userId = UserHandleHidden.getCallingUserId();
        int uid = BuildUtils.isAtLeastT()
                ? pm.getPackageUid(packageName, 0L, userId)
                : pm.getPackageUid(packageName, (int) 0, userId);
        if (uid == Process.SYSTEM_UID) {
            if (enabled) {
                if (mSkipSystemServer) {
                    mSkipSystemServer = false;
                    touch(SKIP_SYSTEM_SERVER, false);
                }
            } else {
                if (mSkipSystemServer) return;
                String[] packages = mAppUidMap.get(Process.SYSTEM_UID);
                if (packages == null || packages.length == 0) return;
                for (String pkg : packages) {
                    if (packageName.equals(pkg)) continue;
                    if (AppConstants.ANDROID.equals(pkg)) continue;
                    if (mAppManager.isEnabled(pkg)) return;
                }
                mSkipSystemServer = true;
                touch(SKIP_SYSTEM_SERVER, true);
            }
        }
    }

    @Override public ModuleInfo[] getEnabledModulesFor(String packageName) {
        if (mSafeModeEnabled) return null;

        if (Dreamland.MANAGER_PACKAGE_NAME.equals(packageName)) return null;

        boolean enabled = mGlobalModeEnabled || mAppManager.isEnabled(packageName);
        if (!enabled) return null;

        return mEnabledModuleCache.get(packageName);
    }

    public ModuleInfo[] getEnabledModulesForSystemServer() {
        if (mSafeModeEnabled) return null;
        if (!(mGlobalModeEnabled || mAppManager.isEnabled(AppConstants.ANDROID))) return null;
        return mEnabledModuleCache.get(AppConstants.ANDROID);
    }

    @Override public String[] getAllEnabledModules() throws RemoteException {
        enforceManagerOrEnabledModule("getAllEnabledModules");
        String[] modules = mAllEnabledModuleCache;
        if (modules == null) {
            synchronized (mModuleManager) {
                if (mAllEnabledModuleCache == null) {
                    Set<String> set = mModuleManager.getAllEnabled();
                    modules = mAllEnabledModuleCache = set.toArray(new String[set.size()]);
                } else {
                    modules = mAllEnabledModuleCache;
                }
            }
        }
        return modules;
    }

    @Override
    public void setModuleEnabled(String packageName, boolean enabled) throws RemoteException {
        enforceManager("setModuleEnabled");
        if (enabled) {
            ApplicationInfo appInfo = BuildUtils.isAtLeastT()
                    ? pm.getApplicationInfo(packageName, 0L, UserHandleHidden.getCallingUserId())
                    : pm.getApplicationInfo(packageName, (int) 0, UserHandleHidden.getCallingUserId());
            String apkPath = getModulePath(appInfo);
            if (apkPath == null) {
                DLog.e(TAG, "No valid apk found for module " + packageName);
                return;
            }
            mModuleManager.enable(packageName, apkPath, appInfo.nativeLibraryDir);
            ensureModulePrefsDirs(Collections.singleton(packageName));
        } else {
            mModuleManager.disable(packageName);
        }
        clearModuleCache();
    }

    public void clearModuleCache() {
        synchronized (mModuleManager) {
            // Invalidate caches.
            mAllEnabledModuleCache = null;
            mEnabledModuleCache.evictAll();
        }
    }

    @Override public boolean isSafeModeEnabled() throws RemoteException {
        enforceManagerOrEnabledModule("isSafeModeEnabled");
        return mSafeModeEnabled;
    }

    @Override public void setSafeModeEnabled(boolean enabled) throws RemoteException {
        enforceManager("setSafeModeEnabled");
        mSafeModeEnabled = enabled;
        touch(SAFE_MODE_FILENAME, enabled);
    }

    @Override public void reload() throws RemoteException {
        enforceManagerOrShell("reload");
        mModuleManager.loadFromDisk();
        mAppManager.loadFromDisk();
        mSafeModeEnabled = new File(Dreamland.BASE_DIR, SAFE_MODE_FILENAME).exists();
        mGlobalModeEnabled = new File(Dreamland.BASE_DIR, GLOBAL_MODE_FILENAME).exists();
        mResourcesHookEnabled = new File(Dreamland.BASE_DIR, ENABLE_RESOURCES_FILENAME).exists();
        fixStaleModulePaths();
        clearModuleCache();
        loadPrefsRoot();
        ensureModulePrefsDirs(mModuleManager.getAllEnabled());
    }

    @Override public boolean isResourcesHookEnabled() {
        return mResourcesHookEnabled;
    }

    @Override public void setResourcesHookEnabled(boolean enabled) throws RemoteException {
        enforceManager("setResourcesHookEnabled");
        mResourcesHookEnabled = enabled;
        touch(ENABLE_RESOURCES_FILENAME, enabled);
    }

    @Override public boolean isGlobalModeEnabled() {
        return mGlobalModeEnabled;
    }

    @Override public void setGlobalModeEnabled(boolean enabled) throws RemoteException {
        enforceManager("setGlobalModeEnabled");
        mGlobalModeEnabled = enabled;
        touch(GLOBAL_MODE_FILENAME, enabled);
    }

    @Override public String[] getScopeFor(String module) throws RemoteException {
        enforceManager("getScopeFor");
        synchronized (mModuleManager) {
            return mModuleManager.getScopeFor(module);
        }
    }

    @Override public void setScopeFor(String module, String[] apps) throws RemoteException {
        enforceManager("setScopeFor");
        synchronized (mModuleManager) {
            mModuleManager.setScopeFor(module, apps);
            mEnabledModuleCache.evictAll();
        }
    }

    @Override public boolean cannotHookSystemServer() throws RemoteException {
        enforceManager("cannotHookSystemServer");
        return cannotHookSystemServer;
    }

    /**
     * An update or reinstall moves an app to a new /data/app/<pkg>-<random> dir. If the package
     * monitor missed that (e.g. it happened while it wasn't registered yet), the stored path is
     * dead and the module silently fails to load ("ClassLoader referenced unknown path").
     * Runs before PMS is up, so look the apk up on disk instead.
     */
    private void fixStaleModulePaths() {
        for (java.util.Map.Entry<String, ModuleInfo> entry : mModuleManager.getModules().entrySet()) {
            String packageName = entry.getKey();
            ModuleInfo module = entry.getValue();
            if (module == null || !module.enabled || module.path == null || new File(module.path).exists())
                continue;
            File apk = findInstalledModuleApk(packageName);
            if (apk == null) {
                Log.w(TAG, "Module " + packageName + " not found at " + module.path + " and no current apk found");
                continue;
            }
            String nativePath = module.nativePath;
            if (nativePath != null) {
                // Keep the ABI dir name (arm, arm64, ...)
                nativePath = new File(new File(apk.getParentFile(), "lib"), new File(nativePath).getName()).getPath();
            }
            Log.i(TAG, "Module " + packageName + " moved: " + module.path + " -> " + apk);
            mModuleManager.updateModulePath(packageName, apk.getPath(), nativePath);
        }
    }

    private static File findInstalledModuleApk(String packageName) {
        if (!ModulePrefs.isValidPackageName(packageName)) return null;
        String prefix = packageName + "-";
        File appDir = new File("/data/app");
        String[] names = appDir.list();
        if (names == null) return null;
        for (String name : names) {
            File candidate = null;
            if (name.startsWith(prefix)) {
                candidate = new File(new File(appDir, name), "base.apk");
            } else if (name.startsWith("~~")) {
                // Android 11+: /data/app/~~<random>/<pkg>-<random>/base.apk
                String[] inner = new File(appDir, name).list();
                if (inner == null) continue;
                for (String innerName : inner) {
                    if (innerName.startsWith(prefix)) {
                        candidate = new File(new File(new File(appDir, name), innerName), "base.apk");
                        break;
                    }
                }
            }
            if (candidate != null && candidate.isFile() && ModuleManager.isModuleValid(candidate.getPath()))
                return candidate;
        }
        return null;
    }

    @Override public String getPrefsRoot() {
        // Only hooked processes can reach us, so handing out the (random) path is fine
        return mSafeModeEnabled ? null : mPrefsRoot;
    }

    private void loadPrefsRoot() {
        mPrefsRoot = null;
        if (enabled(LEGACY_XSP_FILENAME)) {
            Log.i(TAG, "New XSharedPreferences disabled by " + LEGACY_XSP_FILENAME);
            return;
        }
        String root;
        try {
            root = IOUtils.readAllString(new File(Dreamland.BASE_DIR, PREFS_ROOT_FILENAME)).trim();
        } catch (IOException e) {
            Log.w(TAG, "No module preferences root, new XSharedPreferences disabled: " + e);
            return;
        }
        if (!ModulePrefs.isValidRoot(root)) {
            Log.e(TAG, "Invalid module preferences root " + root);
            return;
        }
        if (!new File(root).isDirectory()) {
            Log.e(TAG, "Module preferences root " + root + " does not exist");
            return;
        }
        mPrefsRoot = root;
    }

    /** Create {@code <root>/prefs[<user>]/<module>} (owned by us; zygote hands it to the module's uid). */
    private void ensureModulePrefsDirs(Collection<String> modules) {
        String root = mPrefsRoot;
        if (root == null || modules.isEmpty()) return;
        for (int userId : listUsers()) {
            File userDir = ModulePrefs.userPrefsDir(root, userId);
            if (!mkdir0711(userDir)) continue;
            for (String module : modules) {
                if (ModulePrefs.isValidPackageName(module))
                    mkdir0711(new File(userDir, module));
            }
        }
    }

    private static List<Integer> listUsers() {
        List<Integer> users = new ArrayList<>(2);
        users.add(0);
        String[] names = new File("/data/user").list();
        if (names != null) {
            for (String name : names) {
                try {
                    int id = Integer.parseInt(name);
                    if (id > 0 && !users.contains(id)) users.add(id);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return users;
    }

    private static boolean mkdir0711(File dir) {
        if (dir.isDirectory()) return true;
        if (!dir.mkdir() && !dir.isDirectory()) {
            Log.e(TAG, "Failed to create " + dir);
            return false;
        }
        try {
            Os.chmod(dir.getPath(), 0711);
        } catch (ErrnoException e) {
            Log.e(TAG, "Failed to chmod " + dir, e);
        }
        return true;
    }

    private String[] getPackagesForCallingUid() {
        return mAppUidMap.get(Binder.getCallingUid());
    }

    private boolean enabled(String config) {
        return new File(Dreamland.BASE_DIR, config).exists();
    }

    private void touch(String filename, boolean enabled) {
        File file = new File(Dreamland.BASE_DIR, filename);
        try {
            boolean success = enabled ? file.createNewFile() : file.delete();
            if (!success) {
                Log.e(TAG, "Failed to " + (enabled ? "create " : "delete ") + file.getAbsolutePath());
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to create " + file.getAbsolutePath(), e);
        }
    }

    private void enforceManager(String op) throws RemoteException {
        String callingPackage = pm.getNameForUid(Binder.getCallingUid());
        if (!Dreamland.MANAGER_PACKAGE_NAME.equals(callingPackage)) {
            DLog.i(TAG, "Rejecting package " + callingPackage + " to do " + op);
            throw new SecurityException("Only dreamland manager can do: " + op);
        }
    }

    private void enforceManagerOrEnabledModule(String op) throws RemoteException {
        enforceManager(op);
        // FIXME Implement for enabled module
    }

    private void enforceManagerOrShell(String op) throws RemoteException {
        int callingUid = Binder.getCallingUid();
        if (callingUid == ROOT_UID || callingUid == SYSTEM_UID || callingUid == SHELL_UID) return;
        String callingPackage = pm.getNameForUid(callingUid);
        if (!Dreamland.MANAGER_PACKAGE_NAME.equals(callingPackage))
            throw new SecurityException("Only root/system/shell/manager process can " + op);
    }
}
