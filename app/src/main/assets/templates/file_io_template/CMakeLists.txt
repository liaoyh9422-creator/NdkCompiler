cmake_minimum_required(VERSION 3.10.2)
project({{LIB_NAME}}_fileio C)

set(CMAKE_C_STANDARD 11)

add_executable({{LIB_NAME}} main.c)

find_library(log-lib log)
target_link_libraries({{LIB_NAME}} ${log-lib})