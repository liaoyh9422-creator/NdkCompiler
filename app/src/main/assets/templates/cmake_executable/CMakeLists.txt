cmake_minimum_required(VERSION 3.10.2)
project({{LIB_NAME}}_project C)

set(CMAKE_C_STANDARD 11)

# 可执行文件
add_executable({{LIB_NAME}}
        main.c
)

# 链接 Android log 库
find_library(log-lib log)
target_link_libraries({{LIB_NAME}} ${log-lib})