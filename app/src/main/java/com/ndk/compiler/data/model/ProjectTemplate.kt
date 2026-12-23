package com.ndk.compiler.data.model

/**
 * 项目模板类型。
 *
 * 模板内容以资源文件形式存放在 assets/templates/<枚举名小写>/ 下。
 */
enum class ProjectTemplate(
    val displayName: String,
    val description: String
) {
    SHARED_LIBRARY(
        "共享库 (.so)",
        "Clang 编译：创建 native.c 源文件工程，输出 .so 共享库"
    ),
    STATIC_LIBRARY(
        "静态库 (.a)",
        "Clang 编译：创建 native.c 源文件工程，输出 .a 静态库"
    ),
    EXECUTABLE(
        "可执行文件",
        "Clang 编译：创建 main.c 源文件工程，输出可执行文件"
    ),
    CPP_EXECUTABLE(
        "C++ 可执行文件",
        "Clang 编译：创建 main.cpp 源文件工程，输出可执行文件（使用 STL）"
    ),
    CMAKE_SHARED_LIBRARY(
        "CMake 共享库",
        "CMake 构建：创建含 CMakeLists.txt 的 .so 共享库工程，含多源文件和头文件"
    ),
    CMAKE_STATIC_LIBRARY(
        "CMake 静态库",
        "CMake 构建：创建含 CMakeLists.txt 的 .a 静态库工程"
    ),
    CMAKE_EXECUTABLE(
        "CMake 可执行文件",
        "CMake 构建：创建含 CMakeLists.txt 的可执行文件工程"
    ),
    CMAKE_CPP_PROJECT(
        "CMake C++ 项目",
        "CMake 构建：多文件 C++ 工程，含类定义、头文件，链接 libc++"
    ),
    CMAKE_MATH_LIBRARY(
        "CMake 数学库",
        "CMake 构建：示例数学运算库，含测试主程序，演示多模块构建"
    ),
    JNI_TEMPLATE(
        "JNI 模板",
        "CMake 构建：JNI 共享库 + Java 调用示例，含 native 方法和头文件"
    ),
    FILE_IO_TEMPLATE(
        "文件 I/O 示例",
        "CMake 构建：可执行文件，演示文件读写操作"
    ),
    THREADING_TEMPLATE(
        "多线程示例",
        "CMake 构建：可执行文件，演示 pthread 多线程编程"
    ),
    NDK_BUILD_SHARED_LIBRARY(
        "ndk-build 共享库",
        "ndk-build 构建：创建含 Android.mk + Application.mk 的 .so 共享库工程"
    ),
    JAVA_BASIC(
        "Java 基础项目",
        "Java 编译：创建 HelloWorld.java，编译为 dex 字节码"
    ),
    JAVA_CONSOLE(
        "Java 控制台交互",
        "Java 编译：带 Scanner 输入的控制台交互程序，编译为 dex"
    );
}

/**
 * 模板工程的文件结构定义。
 */
data class TemplateFile(
    /** 相对于项目根目录的路径 */
    val relativePath: String,
    val content: String
)

/**
 * 模板项目生成结果。
 */
data class TemplateProject(
    val name: String,
    val rootPath: String,
    val files: List<TemplateFile>
)
