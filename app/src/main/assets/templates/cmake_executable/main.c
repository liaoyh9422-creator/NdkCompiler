#include <stdio.h>
#include <stdlib.h>

/*
 * 可执行文件入口。
 * 编译后得到可执行文件。
 */
int main(int argc, char *argv[]) {
    printf("Hello from NDK Compiler!\n");
    printf("Arguments: %d\n", argc);
    for (int i = 0; i < argc; i++) {
        printf("  argv[%d]: %s\n", i, argv[i]);
    }
    return 0;
}
