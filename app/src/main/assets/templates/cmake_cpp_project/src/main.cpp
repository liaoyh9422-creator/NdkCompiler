#include "calculator.h"
#include <iostream>

int main() {
    {{LIB_NAME}}::Calculator calc;
    std::cout << "C++ Calculator Demo" << std::endl;
    std::cout << "2 + 3 = " << calc.add(2, 3) << std::endl;
    std::cout << "4 * 5 = " << calc.multiply(4, 5) << std::endl;
    std::cout << "5! = " << calc.factorial(5) << std::endl;
    std::cout << "2^10 = " << calc.power(2.0, 10) << std::endl;
    return 0;
}