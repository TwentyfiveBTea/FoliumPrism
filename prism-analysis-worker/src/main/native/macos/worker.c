#include <jni.h>
#include <limits.h>
#include <mach-o/dyld.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int boot(JNIEnv *env) {
    jclass worker = (*env)->FindClass(env, "io/foliumprism/worker/protocol/WorkerMain");
    if (!worker) return 74;
    jmethodID main = (*env)->GetStaticMethodID(env, worker, "main", "([Ljava/lang/String;)V");
    if (!main) return 75;
    jclass string = (*env)->FindClass(env, "java/lang/String");
    if (!string) return 76;
    jobjectArray args = (*env)->NewObjectArray(env, 0, string, NULL);
    if (!args) return 77;
    (*env)->CallStaticVoidMethod(env, worker, main, args);
    return (*env)->ExceptionCheck(env) ? 78 : 0;
}

// JVM 在新线程内运行，类路径仅包含本版协议、配置与 Java 解析需要的签名包内文件
static void *invoke(void *result) {
    char path[PATH_MAX], full[PATH_MAX];
    uint32_t length = sizeof(path);
    if (_NSGetExecutablePath(path, &length) || !realpath(path, full) || strchr(full, ':')) return NULL;
    const char suffix[] = "/MacOS/FoliumPrismWorker";
    if (strlen(full) <= strlen(suffix)) return NULL;
    char *end = full + strlen(full) - strlen(suffix);
    if (strcmp(end, suffix)) return NULL;
    *end = '\0';
    const char *jars[] = {
        "worker", "jackson-annotations", "jackson-core", "jackson-databind", "snakeyaml-engine", "ecj"
    };
    char cp[sizeof(jars) / sizeof(*jars) * PATH_MAX] = "-Djava.class.path=";
    for (size_t i = 0; i < sizeof(jars) / sizeof(*jars); ++i) {
        size_t start = strlen(cp);
        int count = snprintf(cp + start, sizeof(cp) - start, "%s%s/Resources/worker/lib/%s.jar",
                             i ? ":" : "", full, jars[i]);
        if (count < 0 || count >= PATH_MAX || (size_t)count >= sizeof(cp) - start) return NULL;
    }
    // 输入仅在内存中交付。禁用转储、共享性能文件、动态附加和本地编译
    JavaVMOption options[] = {
        {cp, NULL}, {"-Xint", NULL}, {"-Xmx512m", NULL}, {"-XX:+UseSerialGC", NULL},
        {"-XX:MaxDirectMemorySize=128m", NULL}, {"-XX:MaxMetaspaceSize=128m", NULL},
        {"-XX:ActiveProcessorCount=1", NULL}, {"-XX:-UsePerfData", NULL},
        {"-XX:+DisableAttachMechanism", NULL}, {"-XX:+ExitOnOutOfMemoryError", NULL},
        {"-XX:-CreateCoredumpOnCrash", NULL}, {"-XX:ErrorFile=/dev/null", NULL},
        {"-Djava.io.tmpdir=/var/empty", NULL}, {"-Duser.home=/var/empty", NULL}
    };
    JavaVMInitArgs args = {
        .version = JNI_VERSION_21,
        .nOptions = sizeof(options) / sizeof(*options),
        .options = options,
        .ignoreUnrecognized = JNI_FALSE
    };
    JNIEnv *env;
    JavaVM *vm;
    if (JNI_CreateJavaVM(&vm, (void **) &env, &args) != JNI_OK) return NULL;
    int status = boot(env);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if ((*vm)->DestroyJavaVM(vm) == JNI_OK) *(int *) result = status;
    return NULL;
}

int worker_main(void) {
    int result = 70;
    pthread_t thread;
    pthread_attr_t attr;
    if (pthread_attr_init(&attr)) return 71;
    int failed = pthread_attr_setstacksize(&attr, 4 * 1024 * 1024) ||
                 pthread_create(&thread, &attr, invoke, &result);
    pthread_attr_destroy(&attr);
    if (failed) return 72;
    if (pthread_join(thread, NULL)) return 73;
    return result;
}
