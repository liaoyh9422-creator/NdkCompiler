#include <cstdint>
#include <cstddef>

/*
 * 示例：将两个 int32 相加并返回结果。
 */
extern "C" int32_t native_add(int32_t a, int32_t b) {
    return a + b;
}

/*
 * 示例：计算数组元素之和。
 */
extern "C" int32_t array_sum(const int32_t *arr, size_t len) {
    int32_t sum = 0;
    for (size_t i = 0; i < len; i++) {
        sum += arr[i];
    }
    return sum;
}
