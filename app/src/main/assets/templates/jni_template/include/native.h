#ifndef NATIVE_H
#define NATIVE_H

#include <stdint.h>

/* JNI 导出函数声明 */
int32_t native_add(int32_t a, int32_t b);
int32_t native_mul(int32_t a, int32_t b);
const char *native_version(void);

#endif // NATIVE_H