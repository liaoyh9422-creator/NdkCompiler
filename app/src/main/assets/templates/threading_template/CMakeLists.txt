cmake_minimum_required(VERSION 3.10.2)
project({{LIB_NAME}}_thread C)

set(CMAKE_C_STANDARD 11)

set(THREADS_PREFER_PTHREAD_FLAG ON)
find_package(Threads REQUIRED)

add_executable({{LIB_NAME}} main.c)
target_link_libraries({{LIB_NAME}} Threads::Threads)

find_library(log-lib log)
target_link_libraries({{LIB_NAME}} ${log-lib})