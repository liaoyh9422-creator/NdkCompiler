#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int main() {
    const char *filename = "/data/local/tmp/test_file.txt";
    const char *content = "Hello from NDK Compiler!\nLine 2\nLine 3\n";

    /* 写文件 */
    printf("Writing to: %s\n", filename);
    FILE *fp = fopen(filename, "w");
    if (!fp) {
        perror("fopen write");
        return 1;
    }
    fprintf(fp, "%s", content);
    fclose(fp);
    printf("Written %zu bytes\n", strlen(content));

    /* 读文件 */
    printf("\nReading back:\n");
    fp = fopen(filename, "r");
    if (!fp) {
        perror("fopen read");
        return 1;
    }
    char buf[256];
    while (fgets(buf, sizeof(buf), fp)) {
        printf("  > %s", buf);
    }
    fclose(fp);

    /* 追加写入 */
    fp = fopen(filename, "a");
    if (fp) {
        fprintf(fp, "Appended line\n");
        fclose(fp);
    }

    printf("\nFile I/O demo complete!\n");
    return 0;
}