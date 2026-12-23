cmake_minimum_required(VERSION 3.10.2)
project({{LIB_NAME}}_cpp CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 可执行文件
add_executable({{LIB_NAME}}
        src/main.cpp
        src/calculator.cpp
)

target_include_directories({{LIB_NAME}} PRIVATE include)

# 链接 Android log 库
find_library(log-lib log)
target_link_libraries({{LIB_NAME}} ${log-lib})