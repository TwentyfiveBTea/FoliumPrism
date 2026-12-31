// 仅供同账号正对照，未链接辅助进程入口
int worker_main(void);
int main(void) {
    return worker_main();
}
