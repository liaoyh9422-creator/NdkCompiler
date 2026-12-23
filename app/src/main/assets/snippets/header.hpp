#ifndef NATIVE_HPP
#define NATIVE_HPP

#include <cstdint>
#include <cstddef>

#ifdef __cplusplus
extern "C" {
#endif

/* 函数声明 */
int32_t native_add(int32_t a, int32_t b);
int32_t array_sum(const int32_t *arr, size_t len);

#ifdef __cplusplus
}
#endif

#endif /* NATIVE_HPP */
