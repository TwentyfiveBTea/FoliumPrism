#include <Security/SecTask.h>
#include <arpa/inet.h>
#include <crt_externs.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

int worker_main(void);

static int sandboxed(void) {
    SecTaskRef self = SecTaskCreateFromSelf(NULL);
    if (!self) return 0;
    CFTypeRef value = SecTaskCopyValueForEntitlement(self, CFSTR("com.apple.security.app-sandbox"), NULL);
    CFRelease(self);
    int enabled = value && CFGetTypeID(value) == CFBooleanGetTypeID() && CFEqual(value, kCFBooleanTrue);
    if (value) CFRelease(value);
    return enabled;
}

static int forbid(int resource) {
    struct rlimit zero = {0, 0};
    struct rlimit actual;
    return setrlimit(resource, &zero) == 0 && getrlimit(resource, &actual) == 0 &&
           actual.rlim_cur == 0 && actual.rlim_max == 0;
}

// 启动时核对双栈回环的显式权限拒绝。端口零没有监听服务，本机验收另用自建监听对照
static int network_blocked(int family) {
    struct sockaddr_in four = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    struct sockaddr_in6 six = {.sin6_family = AF_INET6, .sin6_addr = IN6ADDR_LOOPBACK_INIT};
    struct sockaddr *address = family == AF_INET ? (struct sockaddr *) &four : (struct sockaddr *) &six;
    int fd = socket(family, SOCK_STREAM, 0);
    if (fd < 0) return errno == EPERM || errno == EACCES;
    int result = connect(fd, address, family == AF_INET ? sizeof(four) : sizeof(six));
    int rejected = result < 0 && (errno == EPERM || errno == EACCES);
    close(fd);
    return rejected;
}

int main(int argc, char **argv) {
    (void) argv;
    if (argc != 1 || getuid() == 0 || getuid() != geteuid() || getgid() != getegid()) return 64;
    static char *empty[] = {NULL};
    *_NSGetEnviron() = empty;
    for (int fd = 0; fd < 3; ++fd) {
        struct stat info;
        int flags = fcntl(fd, F_GETFL);
        if (flags < 0 || (flags & O_ACCMODE) != (fd == 0 ? O_RDONLY : O_WRONLY)
                || fstat(fd, &info) != 0 || !S_ISFIFO(info.st_mode)) return 65;
    }
    int limit = getdtablesize();
    if (limit < 3) return 66;
    for (int fd = 3; fd < limit; ++fd) {
        if (close(fd) != 0 && errno != EBADF) return 66;
    }
    if (!sandboxed()) return 67;
    // 不分配任务临时区。大小限额禁止数据写入，应用容器内仍可能创建空文件
    if (!forbid(RLIMIT_CORE) || !forbid(RLIMIT_NPROC) || !forbid(RLIMIT_FSIZE)) return 68;
    if (!network_blocked(AF_INET) || !network_blocked(AF_INET6)) return 69;
    return worker_main();
}
