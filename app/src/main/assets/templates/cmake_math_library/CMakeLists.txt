cmake_minimum_required(VERSION 3.10.2)
project({{LIB_NAME}}_math C)

set(CMAKE_C_STANDARD 11)

# 静态数学库
add_library(math_utils STATIC
        src/math_utils.c
)
target_include_directories(math_utils PUBLIC include)

# 测试程序
add_executable({{LIB_NAME}}_test
        test/test_main.c
)
target_link_libraries({{LIB_NAME}}_test math_utils)

# 链接 Android math 库
find_library(m-lib m)
target_link_libraries({{LIB_NAME}}_test ${m-lib})