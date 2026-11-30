#!/system/bin/sh

MODDIR=${0%/*}
DATADIR=/data/misc/dreamland

# New XSharedPreferences: shared dir for module preferences, see ModulePrefs.java.
# A random name under /data/misc, owned by system (system_server creates one dir per enabled
# module, zygote hands it to the module's uid), traversable by everyone, labeled magisk_file
# so every SELinux domain may read it. Its path is only given to processes Dreamland hooks.
# Create $DATADIR/legacy_xsharedprefs to turn this off.
if [ -d "$DATADIR" ]; then
  PREFS_ROOT=$(cat "$DATADIR/prefs_root" 2>/dev/null)
  if [ "${PREFS_ROOT%/*}" != "/data/misc" ] || [ "${PREFS_ROOT##*/}" = "" ] || [ "${PREFS_ROOT##*/}" = "dreamland" ]; then
    PREFS_ROOT="/data/misc/$(cat /proc/sys/kernel/random/uuid)"
    echo "$PREFS_ROOT" > "$DATADIR/prefs_root"
  fi
  chown 1000:1000 "$DATADIR/prefs_root"
  chmod 0600 "$DATADIR/prefs_root"
  chcon u:object_r:system_data_file:s0 "$DATADIR/prefs_root"

  mkdir -p "$PREFS_ROOT"
  chown 1000:1000 "$PREFS_ROOT"
  chmod 0711 "$PREFS_ROOT"
  chcon -R u:object_r:magisk_file:s0 "$PREFS_ROOT"

  # Drop the preferences of modules that are no longer installed
  if [ -f /data/system/packages.list ]; then
    for MODULE_PREFS in "$PREFS_ROOT"/prefs*/*; do
      [ -d "$MODULE_PREFS" ] || continue
      grep -q "^${MODULE_PREFS##*/} " /data/system/packages.list || rm -rf "$MODULE_PREFS"
    done
  fi
fi

[ -f "${MODDIR}/sepolicy.rule" ] && exit 0

magiskpolicy --live "allow system_server system_server process execmem" \
"allow system_server apk_data_file file execute"
