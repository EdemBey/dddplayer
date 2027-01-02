#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "DiscMenu", __VA_ARGS__)

/** The linker looks for a dependency among the loaded libraries by name, so they only have to be loaded beforehand. */
static void load_java(const char *home) {
    char dirs[2][PATH_MAX];
    snprintf(dirs[0], PATH_MAX, "%s/lib/server", home);
    snprintf(dirs[1], PATH_MAX, "%s/lib", home);
    for (int pass = 0, loaded = 1; loaded && pass < 8; pass++) {
        loaded = 0;
        for (int i = 0; i < 2; i++) {
            DIR *dir = opendir(dirs[i]);
            if (!dir) continue;
            for (struct dirent *e; (e = readdir(dir));) {
                size_t n = strlen(e->d_name);
                if (n < 4 || strcmp(e->d_name + n - 3, ".so") || !strcmp(e->d_name, "libjsig.so")) continue;
                char path[PATH_MAX + 256];
                snprintf(path, sizeof path, "%s/%s", dirs[i], e->d_name);
                if (dlopen(path, RTLD_NOW | RTLD_NOLOAD)) continue;
                if (dlopen(path, RTLD_NOW)) loaded = 1;
                else if (pass > 3) LOG("%s", dlerror());
            }
            closedir(dir);
        }
    }
}
