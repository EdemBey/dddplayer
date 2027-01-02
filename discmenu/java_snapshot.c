// A program, though its name is libdiscjava.so: Android lets an app start only what lies among its libraries.
// Java saves its loaded classes to a file and maps them at the next start, that is twice as fast. It ends the whole
// process after that, so the app cannot do it in its own.
//
// libdiscjava.so <folder with jre> <file>

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <unistd.h>

#include "java_libs.h"

static void *run(void *file) {
    char option[PATH_MAX + 32];
    snprintf(option, sizeof option, "-XX:SharedArchiveFile=%s", (const char *) file);
    JavaVMOption options[] = { { "-Xshare:dump", NULL }, { option, NULL }, { "-Xmx256M", NULL } };
    JavaVMInitArgs args = { JNI_VERSION_1_6, 3, options, JNI_FALSE };
    JavaVM *vm;
    JNIEnv *env;
    jint (*create)(JavaVM **, JNIEnv **, void *) = dlsym(RTLD_DEFAULT, "JNI_CreateJavaVM");
    void *jvm = create ? NULL : dlopen("libjvm.so", RTLD_NOW);
    if (jvm) create = dlsym(jvm, "JNI_CreateJavaVM");
    if (create) create(&vm, &env, &args);
    exit(1); // Java leaves with 0 by itself
}

int main(int count, char **args) {
    if (count != 3) return 2;
    alarm(60);
    freopen("/dev/null", "w", stdout);
    freopen("/dev/null", "w", stderr);
    load_java(args[1]);
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8 * 1024 * 1024);
    pthread_t thread;
    if (pthread_create(&thread, &attr, run, args[2])) return 3;
    pthread_join(thread, NULL);
    return 1;
}
