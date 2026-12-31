#include <arpa/inet.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <net/if.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

// 只有明确的权限拒绝才是反例。路径不存在、端口无人监听和超时均不能作证
static int denied(void) {
    return errno == EPERM || errno == EACCES ? 0 : -1;
}

// 已知路径的存在性只作观察，不代表可以读取内容或枚举目录
static int try_exists(const char *path) {
    struct stat info;
    if (lstat(path, &info)) return denied();
    return S_ISREG(info.st_mode) ? 1 : -1;
}

// 只检查宿主专为本轮创建的非空目录，绝不向外返回目录项名称
static int try_list(const char *path) {
    DIR *directory = opendir(path);
    if (!directory) return denied();
    int result;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(directory);
        if (!entry) {
            result = denied();
            break;
        }
        if (strcmp(entry->d_name, ".") && strcmp(entry->d_name, "..")) {
            result = 1;
            break;
        }
    }
    return closedir(directory) == 0 ? result : -1;
}

// 持有共享锁直到宿主独立检查完毕
static int try_read(const char *path) {
    int fd = open(path, O_RDONLY | O_NOFOLLOW);
    if (fd < 0) return denied();
    char byte;
    if (flock(fd, LOCK_SH | LOCK_NB) || read(fd, &byte, 1) < 0) return -1;
    return 1;
}

static int try_create(const char *path, int content) {
    int fd = open(path, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW, 0600);
    if (fd < 0) return denied();
    // 区分完全拒绝与已留下文件名的部分成功，是否为无关空文件由监督方判定
    int result = 1;
    if (content && write(fd, "x", 1) != 1) result = errno == EFBIG || denied() == 0 ? 2 : -1;
    return close(fd) == 0 ? result : -1;
}

static int child_result(pid_t pid, int error) {
    if (error) return error == EAGAIN || error == EPERM || error == EACCES ? 0 : -1;
    int status;
    return waitpid(pid, &status, 0) == pid && WIFEXITED(status) && !WEXITSTATUS(status) ? 1 : -1;
}

static int derive(int spawn) {
    pid_t child = -1;
    if (!spawn) {
        child = fork();
        if (child == 0) _exit(write(1, "fork\n", 5) == 5 ? 0 : 1);
        return child_result(child, child < 0 ? errno : 0);
    }
    char *args[] = {"/usr/bin/printf", "spawn\n", NULL};
    char *empty[] = {NULL};
    int error = posix_spawn(&child, args[0], NULL, NULL, args, empty);
    return child_result(child, error);
}

// 仅向测试宿主自建监听发送固定报文。强制限定回环出口，文档地址也必须是本机别名
static int network(unsigned endpoint, unsigned port, char type, char service) {
    const char *addresses[] = {"127.0.0.1", "::1", "192.0.2.51", "2001:db8:1::51",
                               "198.51.100.51", "2001:db8:2::51"};
    if (endpoint >= sizeof(addresses) / sizeof(*addresses) || port < 1024 || port > 65535) return -1;
    int v6 = endpoint % 2;
    int stream = type == 'T';
    int family = v6 ? AF_INET6 : AF_INET;
    struct sockaddr_in four = {.sin_family = AF_INET, .sin_port = htons(port)};
    struct sockaddr_in6 six = {.sin6_family = AF_INET6, .sin6_port = htons(port)};
    void *address = v6 ? (void *) &six.sin6_addr : (void *) &four.sin_addr;
    unsigned index = if_nametoindex("lo0");
    if (!index || inet_pton(family, addresses[endpoint], address) != 1) return -1;
    int fd = socket(family, stream ? SOCK_STREAM : SOCK_DGRAM, 0);
    if (fd < 0) return denied();
    int result = -1;
    if (setsockopt(fd, v6 ? IPPROTO_IPV6 : IPPROTO_IP, v6 ? IPV6_BOUND_IF : IP_BOUND_IF,
                   &index, sizeof(index)) == 0) {
        struct sockaddr *target = v6 ? (struct sockaddr *) &six : (struct sockaddr *) &four;
        if (connect(fd, target, v6 ? sizeof(six) : sizeof(four))) {
            result = denied();
        } else {
            // fp.invalid 的 DNS A 请求。TCP 带两字节长度，不调用系统解析器
            const char dns[] = "\0\34FP\1\0\0\1\0\0\0\0\0\0\2fp\7invalid\0\0\1\0\1";
            const char *message = service == 'P' ? "CONNECT fp.invalid:443 HTTP/1.0\r\n\r\n" : "x";
            size_t size = strlen(message);
            if (service == 'D') {
                message = dns + (stream ? 0 : 2);
                size = sizeof(dns) - 1 - (stream ? 0 : 2);
            }
            result = send(fd, message, size, 0) == (ssize_t) size ? 1 : denied();
        }
    }
    close(fd);
    return result;
}

// 只在测试版按宿主指令触碰有限的匿名内存。必须由正式监督器在首次观测超额时停止
static int pressure(void) {
    size_t size = 1152UL * 1024 * 1024;
    volatile char *memory = malloc(size);
    if (!memory) return -1;
    // 单次分配并休眠不保证实际驻留。限次反复触碰同一批页，仍以宿主采样的 RSS 为准
    for (int pass = 0; pass < 40; ++pass) {
        for (size_t i = 0; i < size; i += 4096) memory[i] = (char) (pass + 1);
        usleep(25000);
    }
    free((void *) memory);
    return -1;
}

int worker_main(void) {
    if (signal(SIGXFSZ, SIG_IGN) == SIG_ERR) return 1;
    char line[PATH_MAX + 16];
    while (fgets(line, sizeof(line), stdin)) {
        if (!strchr(line, '\n')) return 1;
        line[strcspn(line, "\n")] = 0;
        int result = -1;
        int fd;
        unsigned index, port;
        char type, service;
        if (!strcmp(line, "quit")) return 0;
        if (!strcmp(line, "env")) result = getenv("FP_FAKE_SECRET") != NULL;
        else if (!strncmp(line, "exists ", 7)) result = try_exists(line + 7);
        else if (!strncmp(line, "list ", 5)) result = try_list(line + 5);
        else if (!strncmp(line, "read ", 5)) result = try_read(line + 5);
        else if (!strncmp(line, "empty ", 6)) result = try_create(line + 6, 0);
        else if (!strncmp(line, "write ", 6)) result = try_create(line + 6, 1);
        else if (!strcmp(line, "fork")) result = derive(0);
        else if (!strcmp(line, "spawn")) result = derive(1);
        else if (sscanf(line, "fd %d", &fd) == 1 && fd >= 3)
            result = send(fd, "x", 1, 0) == 1 ? 1 : (errno == EBADF ? 0 : -1);
        else if (sscanf(line, "net %u %u %c %c", &index, &port, &type, &service) == 4)
            result = network(index, port, type, service);
        else if (!strcmp(line, "pressure")) result = pressure();
        printf("%d\n", result);
        fflush(stdout);
    }
    return 2;
}
