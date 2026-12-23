#include "math_utils.h"

int32_t gcd(int32_t a, int32_t b) {
    while (b != 0) {
        int32_t t = b;
        b = a % b;
        a = t;
    }
    return a < 0 ? -a : a;
}

int32_t lcm(int32_t a, int32_t b) {
    if (a == 0 || b == 0) return 0;
    return (a / gcd(a, b)) * b;
}

int is_prime(int32_t n) {
    if (n < 2) return 0;
    if (n < 4) return 1;
    if (n % 2 == 0) return 0;
    for (int32_t i = 3; (int64_t)i * i <= n; i += 2) {
        if (n % i == 0) return 0;
    }
    return 1;
}

int64_t fibonacci(int32_t n) {
    if (n < 0) return 0;
    if (n <= 1) return n;
    int64_t a = 0, b = 1;
    for (int32_t i = 2; i <= n; i++) {
        int64_t t = a + b;
        a = b;
        b = t;
    }
    return b;
}