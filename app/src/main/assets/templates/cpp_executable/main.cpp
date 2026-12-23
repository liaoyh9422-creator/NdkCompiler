#include <iostream>
#include <vector>
#include <string>
#include <algorithm>

int main() {
    std::cout << "Hello from C++ NDK Compiler!" << std::endl;

    // 演示 STL 容器
    std::vector<std::string> items = {"banana", "apple", "cherry", "date"};
    std::sort(items.begin(), items.end());

    std::cout << "Sorted items:" << std::endl;
    for (const auto &item : items) {
        std::cout << "  " << item << std::endl;
    }

    // 演示 lambda
    auto sum = [](int a, int b) { return a + b; };
    std::cout << "3 + 4 = " << sum(3, 4) << std::endl;

    return 0;
}
