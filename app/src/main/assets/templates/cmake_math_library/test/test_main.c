#include "math_utils.h"
#include <stdio.h>

int main() {
    printf("Math Utils Test\n");
    printf("================\n");
    printf("gcd(12, 18) = %d\n", gcd(12, 18));
    printf("lcm(4, 6) = %d\n", lcm(4, 6));
    printf("is_prime(17) = %d\n", is_prime(17));
    printf("is_prime(18) = %d\n", is_prime(18));
    printf("fibonacci(20) = %lld\n", (long long)fibonacci(20));

    printf("\nPrimes up to 30: ");
    for (int i = 2; i <= 30; i++) {
        if (is_prime(i)) printf("%d ", i);
    }
    printf("\n");
    return 0;
}