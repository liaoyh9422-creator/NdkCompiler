cmake_minimum_required(VERSION 3.10.2)
project({{LIB_NAME}}_jni C)

set(CMAKE_C_STANDARD 11)

# JNI 共享库
add_library({{LIB_NAME}} SHARED
        src/native.c
)

# 头文件
target_include_directories({{LIB_NAME}} PRIVATE include)

# 链接 Android log 库
find_library(log-lib log)
target_link_libraries({{LIB_NAME}} ${log-lib})