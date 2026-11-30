package de.robv.android.xposed;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.StrictMode;
import android.preference.PreferenceManager;
import android.util.Log;

import com.android.internal.util.XmlUtils;

import org.xmlpull.v1.XmlPullParserException;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * This class is basically the same as SharedPreferencesImpl from AOSP, but
 * read-only and without listeners support. Instead, it is made to be
 * compatible with all ROMs.
 *
 * <p>Dreamland: the framework can install a {@link PrefsLocator} that points module preferences to a
 * directory every hooked process can read (the "New XSharedPreferences" model also used by LSPosed).
 * When no locator is installed, or it has nothing for a package, the classic
 * {@code /data/data/<package>/shared_prefs/<name>.xml} path is used, exactly as before.
 */
public final class XSharedPreferences implements SharedPreferences {
	private static final String TAG = "XSharedPreferences";
	private static final Pattern LEGACY_PREFS_PATH = Pattern.compile(
			"^/data/(?:data|user/\\d+|user_de/\\d+)/([^/]+)/shared_prefs/([^/]+)\\.xml$");
	private static Loader sLoader = Loader.SYNC;
	private static volatile PrefsLocator sPrefsLocator;
	private final File mFile;
	private Map<String, Object> mMap;
	private boolean mLoaded = false;
	private long mLastModified;
	private long mFileSize;

	public interface Loader {
		Loader SYNC = (pref, action) -> {
			StrictMode.ThreadPolicy policy = StrictMode.allowThreadDiskReads();
			try {
				action.run();
			} finally {
				StrictMode.setThreadPolicy(policy);
			}
		};
		Loader ASYNC = (pref, action) -> new Thread("XSharedPreferences-load") {
			@Override public void run() {
				synchronized (pref) {
					action.run();
				}
			}
		}.start();
		void run(XSharedPreferences pref, Runnable action);
	}

	/**
	 * Dreamland: resolves where the preferences of a module really live.
	 */
	public interface PrefsLocator {
		/**
		 * @param packageName The package that owns the preferences.
		 * @param prefFileName The file name without ".xml".
		 * @return The file to read, or {@code null} to use the classic data directory path.
		 */
		File locate(String packageName, String prefFileName);
	}

	public static void setLoader(Loader loader) {
		sLoader = loader;
	}

	/** Dreamland internal. Not part of the Xposed API, modules must not call this. */
	public static void setPrefsLocator(PrefsLocator locator) {
		sPrefsLocator = locator;
	}

	/**
	 * Read settings from the specified file.
	 * @param prefFile The file to read the preferences from.
	 */
	public XSharedPreferences(File prefFile) {
		this(remapLegacyFile(prefFile), 0);
	}

	/**
	 * Read settings from the default preferences for a package.
	 * These preferences are returned by {@link PreferenceManager#getDefaultSharedPreferences}.
	 * @param packageName The package name.
	 */
	public XSharedPreferences(String packageName) {
		this(packageName, packageName + "_preferences");
	}

	/**
	 * Read settings from a custom preferences file for a package.
	 * These preferences are returned by {@link Context#getSharedPreferences(String, int)}.
	 * @param packageName The package name.
	 * @param prefFileName The file name without ".xml".
	 */
	public XSharedPreferences(String packageName, String prefFileName) {
		this(locate(packageName, prefFileName), 0);
	}

	private XSharedPreferences(File resolvedFile, int unused) {
		mFile = resolvedFile;
		startLoadFromDisk();
	}

	private static File legacyFile(String packageName, String prefFileName) {
		return new File(Environment.getDataDirectory(), "data/" + packageName + "/shared_prefs/" + prefFileName + ".xml");
	}

	private static File locate(String packageName, String prefFileName) {
		PrefsLocator locator = sPrefsLocator;
		if (locator != null) {
			try {
				File located = locator.locate(packageName, prefFileName);
				if (located != null) return located;
			} catch (Throwable e) {
				Log.w(TAG, "PrefsLocator failed for " + packageName + "/" + prefFileName, e);
			}
		}
		return legacyFile(packageName, prefFileName);
	}

	// Modules that build the legacy path themselves get the same redirection.
	private static File remapLegacyFile(File prefFile) {
		if (prefFile == null || sPrefsLocator == null) return prefFile;
		Matcher m = LEGACY_PREFS_PATH.matcher(prefFile.getPath());
		if (!m.matches()) return prefFile;
		File located = locate(m.group(1), m.group(2));
		return located != null ? located : prefFile;
	}

	/**
	 * Tries to make the preferences file world-readable.
	 *
	 * <p><strong>Warning:</strong> This is only meant to work around permission "fix" functions that are part
	 * of some recoveries. It doesn't replace the need to open preferences with {@code MODE_WORLD_READABLE}
	 * in the module's UI code. Otherwise, Android will set stricter permissions again during the next save.
	 *
	 * <p>This will only work if executed as root (e.g. {@code initZygote()}) and only if SELinux is disabled.
	 *
	 * @return {@code true} in case the file could be made world-readable.
	 */
	@SuppressLint("SetWorldReadable")
	public boolean makeWorldReadable() {
		if (!mFile.exists()) // Just in case - the file should never be created if it doesn't exist.
			return false;

		return mFile.setReadable(true, false);
	}

	/**
	 * Returns the file that is backing these preferences.
	 *
	 * <p><strong>Warning:</strong> The file might not be accessible directly.
	 */
	public File getFile() {
		return mFile;
	}

	private void startLoadFromDisk() {
		synchronized (this) {
			mLoaded = false;
		}
		sLoader.run(this, this::loadFromDiskLocked);
	}

	@SuppressWarnings({ "rawtypes", "unchecked" })
	private void loadFromDiskLocked() {
		if (mLoaded) {
			return;
		}

		Map map = null;
		boolean keepCurrent = false;
		BufferedInputStream in = null;
		// Both are 0 if the file is missing or cannot be stat()ed.
		long lastModified = mFile.lastModified();
		long fileSize = mFile.length();
		try {
			if (mMap != null && lastModified == mLastModified && fileSize == mFileSize) {
				// The file is unchanged, keep the current values
				map = mMap;
			} else {
				in = new BufferedInputStream(new FileInputStream(mFile), 4 * 1024);
				map = XmlUtils.readMapXml(in);
			}
		} catch (FileNotFoundException ignored) {
			// Missing or unreadable. SharedPreferencesImpl has a canRead() check, so it doesn't log anything here
		} catch (XmlPullParserException | IOException e) {
			// Most likely we raced with the module UI writing the file. Keep the old values and try again
			// on the next reload() instead of silently resetting everything to defaults.
			Log.w(TAG, "getSharedPreferences", e);
			keepCurrent = mMap != null;
		} finally {
			if (in != null) {
				try {
					in.close();
				} catch (IOException ignored) {
				}
			}
		}

		mLoaded = true;
		if (map != null) {
			mMap = map;
			mLastModified = lastModified;
			mFileSize = fileSize;
		} else if (!keepCurrent) {
			mMap = new HashMap<>();
			// Remember the state we saw, so hasFileChanged() doesn't report a missing file as changed forever
			mLastModified = lastModified;
			mFileSize = fileSize;
		}
		if (Thread.holdsLock(this)) {
			notifyAll();
		}
	}

	/**
	 * Reload the settings from file if they have changed.
	 *
	 * <p><strong>Warning:</strong> With enforcing SELinux, this call might be quite expensive.
	 */
	public synchronized void reload() {
		if (hasFileChanged())
			startLoadFromDisk();
	}

	/**
	 * Check whether the file has changed since the last time it has been loaded.
	 *
	 * <p><strong>Warning:</strong> With enforcing SELinux, this call might be quite expensive.
	 */
	public synchronized boolean hasFileChanged() {
		final StrictMode.ThreadPolicy oldPolicy = StrictMode.allowThreadDiskReads();
		try {
			// Dreamland: a missing file used to always count as "changed", so modules calling reload()
			// in hot paths (e.g. XInternalSD in every storage hook) re-read it on every call, and with
			// pine-xposed 0.1.0 started a new thread each time.
			return mFile.lastModified() != mLastModified || mFile.length() != mFileSize;
		} finally {
			StrictMode.setThreadPolicy(oldPolicy);
		}
	}

	private void awaitLoadedLocked() {
		while (!mLoaded) {
			try {
				wait();
			} catch (InterruptedException ignored) {
			}
		}
	}

	/** @hide */
	@Override
	public Map<String, ?> getAll() {
		synchronized (this) {
			awaitLoadedLocked();
			return new HashMap<>(mMap);
		}
	}

	/** @hide */
	@Override
	public String getString(String key, String defValue) {
		synchronized (this) {
			awaitLoadedLocked();
			String v = (String)mMap.get(key);
			return v != null ? v : defValue;
		}
	}

	/** @hide */
	@Override
	@SuppressWarnings("unchecked")
	public Set<String> getStringSet(String key, Set<String> defValues) {
		synchronized (this) {
			awaitLoadedLocked();
			Set<String> v = (Set<String>) mMap.get(key);
			return v != null ? v : defValues;
		}
	}

	/** @hide */
	@Override
	public int getInt(String key, int defValue) {
		synchronized (this) {
			awaitLoadedLocked();
			Integer v = (Integer)mMap.get(key);
			return v != null ? v : defValue;
		}
	}

	/** @hide */
	@Override
	public long getLong(String key, long defValue) {
		synchronized (this) {
			awaitLoadedLocked();
			Long v = (Long)mMap.get(key);
			return v != null ? v : defValue;
		}
	}

	/** @hide */
	@Override
	public float getFloat(String key, float defValue) {
		synchronized (this) {
			awaitLoadedLocked();
			Float v = (Float)mMap.get(key);
			return v != null ? v : defValue;
		}
	}

	/** @hide */
	@Override
	public boolean getBoolean(String key, boolean defValue) {
		synchronized (this) {
			awaitLoadedLocked();
			Boolean v = (Boolean)mMap.get(key);
			return v != null ? v : defValue;
		}
	}

	/** @hide */
	@Override
	public boolean contains(String key) {
		synchronized (this) {
			awaitLoadedLocked();
			return mMap.containsKey(key);
		}
	}

	/** @deprecated Not supported by this implementation. */
	@Deprecated
	@Override
	public Editor edit() {
		throw new UnsupportedOperationException("read-only implementation");
	}

	/** @deprecated Not supported by this implementation. */
	@Deprecated
	@Override
	public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
		throw new UnsupportedOperationException("listeners are not supported in this implementation");
	}

	/** @deprecated Not supported by this implementation. */
	@Deprecated
	@Override
	public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
		throw new UnsupportedOperationException("listeners are not supported in this implementation");
	}
}
