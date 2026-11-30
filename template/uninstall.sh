PREFS_ROOT=$(cat /data/misc/dreamland/prefs_root 2>/dev/null)
if [ "${PREFS_ROOT%/*}" = "/data/misc" ] && [ -n "${PREFS_ROOT##*/}" ] && [ "${PREFS_ROOT##*/}" != "dreamland" ]; then
  rm -rf "$PREFS_ROOT"
fi
rm -rf /data/misc/dreamland

# Before v22
rm -rf /data/misc/riru/modules/dreamland

# After v22
rm -rf /data/adb/riru/modules/dreamland
