#ifndef MATH_UTILS_H
#define MATH_UTILS_H

#include <stdint.h>

/* 最大公约数 */
int32_t gcd(int32_t a, int32_t b);

/* 最小公倍数 */
int32_t lcm(int32_t a, int32_t b);

/* 判断是否为素数 */
int is_prime(int32_t n);

/* 斐波那契数列第 n 项 */
int64_t fibonacci(int32_t n);

#endif // MATH_UTILS_H