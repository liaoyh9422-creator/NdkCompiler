#include "native.h"
#include <android/log.h>
#include <string.h>

#define LOG_TAG "{{LIB_NAME}}"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

int32_t native_add(int32_t a, int32_t b) {
    LOGI("native_add(%d, %d)", a, b);
    return a + b;
}

int32_t native_mul(int32_t a, int32_t b) {
    LOGI("native_mul(%d, %d)", a, b);
    return a * b;
}

const char *native_version(void) {
    return "1.0.0";
}
