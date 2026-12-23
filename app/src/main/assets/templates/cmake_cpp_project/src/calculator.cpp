#include "calculator.h"
#include <cmath>

namespace {{LIB_NAME}} {

int Calculator::add(int a, int b) {
    return a + b;
}

int Calculator::multiply(int a, int b) {
    return a * b;
}

int Calculator::factorial(int n) {
    if (n <= 1) return 1;
    return n * factorial(n - 1);
}

double Calculator::power(double base, int exp) {
    return std::pow(base, exp);
}

} // namespace {{LIB_NAME}}