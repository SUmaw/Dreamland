//
// New XSharedPreferences: hand the module's preferences dir to the module's uid.
//
// DreamlandManagerService (system_server, uid 1000, no CAP_CHOWN) creates
// <root>/prefs[<user>]/<module> for every enabled module. Right before an app process is
// specialized we are still root in zygote, so if a dir exists for this package and isn't owned
// by the app yet, chown it (and anything a previous install with another uid left in it).
// See ModulePrefs.java for the whole picture.
//

#include <cctype>
#include <cerrno>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include "dreamland.h"
#include "../utils/log.h"

using namespace dreamland;

static constexpr const char* kPrefsRootFile = "/data/misc/dreamland/prefs_root";
static constexpr const char* kPrefsRootParent = "/data/misc/";
static constexpr int kPerUserRange = 100000;
static constexpr int kFirstAppId = 10000;
static constexpr int kFirstIsolatedAppId = 90000;

static bool IsValidPackageName(const char* name) {
    size_t len = strlen(name);
    if (len == 0 || len > 255 || name[0] == '.') return false;
    for (size_t i = 0; i < len; i++) {
        auto c = static_cast<unsigned char>(name[i]);
        if (!(isalnum(c) || c == '.' || c == '_')) return false;
    }
    return true;
}

// Keep in sync with ModulePrefs.isValidRoot(): exactly one path component below /data/misc
static bool ReadPrefsRoot(std::string& out) {
    int fd = TEMP_FAILURE_RETRY(open(kPrefsRootFile, O_RDONLY | O_CLOEXEC));
    if (fd < 0) return false;
    char buf[256];
    ssize_t n = TEMP_FAILURE_RETRY(read(fd, buf, sizeof(buf) - 1));
    close(fd);
    if (n <= 0) return false;
    buf[n] = '\0';
    while (n > 0 && isspace(static_cast<unsigned char>(buf[n - 1]))) buf[--n] = '\0';

    size_t prefix_len = strlen(kPrefsRootParent);
    if (static_cast<size_t>(n) <= prefix_len || strncmp(buf, kPrefsRootParent, prefix_len) != 0) return false;
    const char* name = buf + prefix_len;
    if (strchr(name, '/') != nullptr || strcmp(name, ".") == 0 || strcmp(name, "..") == 0) return false;
    out.assign(buf, static_cast<size_t>(n));
    return true;
}

void Dreamland::PrepareModulePrefsDir(JNIEnv* env, int uid, jstring app_data_dir) {
    if (app_data_dir == nullptr) return;
    int app_id = uid % kPerUserRange;
    if (app_id < kFirstAppId || app_id >= kFirstIsolatedAppId) return;

    std::string path;
    if (!ReadPrefsRoot(path)) return; // Not set up (or redirection unsupported), nothing to do

    const char* data_dir = env->GetStringUTFChars(app_data_dir, nullptr);
    if (UNLIKELY(data_dir == nullptr)) {
        env->ExceptionClear();
        return;
    }
    const char* slash = strrchr(data_dir, '/');
    bool valid = slash != nullptr && IsValidPackageName(slash + 1);
    if (LIKELY(valid)) {
        int user_id = uid / kPerUserRange;
        path += "/prefs";
        if (user_id != 0) path += std::to_string(user_id);
        path += '/';
        path += slash + 1;
    }
    env->ReleaseStringUTFChars(app_data_dir, data_dir);
    if (UNLIKELY(!valid)) return;

    struct stat st;
    if (lstat(path.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) return; // Not an enabled module
    if (st.st_uid == static_cast<uid_t>(uid) && st.st_gid == static_cast<gid_t>(uid)) return;

    int dir_fd = TEMP_FAILURE_RETRY(open(path.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC));
    if (UNLIKELY(dir_fd < 0)) {
        LOGE("Cannot open module preferences dir: %s", strerror(errno));
        return;
    }
    if (UNLIKELY(fchown(dir_fd, uid, uid) != 0)) {
        LOGE("Cannot chown module preferences dir to %d: %s", uid, strerror(errno));
        close(dir_fd);
        return;
    }
    (void) fchmod(dir_fd, 0711);

    // Files left by a previous install of the module (uninstall + reinstall gets a new uid)
    int list_fd = dup(dir_fd);
    DIR* dir = list_fd >= 0 ? fdopendir(list_fd) : nullptr;
    if (dir != nullptr) {
        while (dirent* entry = readdir(dir)) {
            if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) continue;
            fchownat(dir_fd, entry->d_name, uid, uid, AT_SYMLINK_NOFOLLOW);
        }
        closedir(dir);
    } else if (list_fd >= 0) {
        close(list_fd);
    }
    close(dir_fd);
    LOGI("Module preferences dir handed to uid %d", uid);
}
