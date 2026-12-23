#ifndef CALCULATOR_H
#define CALCULATOR_H

namespace {{LIB_NAME}} {

class Calculator {
public:
    int add(int a, int b);
    int multiply(int a, int b);
    int factorial(int n);
    double power(double base, int exp);
};

} // namespace {{LIB_NAME}}

#endif // CALCULATOR_H