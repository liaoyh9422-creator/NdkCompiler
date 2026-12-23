package com.ndk.compiler.data.model

/**
 * 编译输出类型。
 *
 * - [SHARED_LIBRARY]：输出 .so 动态共享库
 * - [STATIC_LIBRARY]：输出 .a 静态归档库（需 llvm-ar）
 * - [EXECUTABLE]：输出可执行文件（无 lib 前缀和扩展名）
 * - [DEX]：输出 Dalvik 字节码（仅 Java 编译和 JNI 混合编译使用，不在 Clang 模式中显示）
 */
enum class OutputType(val displayName: String, val extension: String, val description: String) {
    SHARED_LIBRARY("共享库 (.so)", "so", "动态链接库，运行时加载"),
    STATIC_LIBRARY("静态库 (.a)", "a", "静态归档库，可链接到其他库"),
    EXECUTABLE("可执行文件", "", "独立的可执行程序"),
    DEX("Dalvik 字节码 (.dex)", "dex", "编译 Java 为 Dalvik 字节码，可在 Android 上加载运行");

    companion object {
        val DEFAULT = SHARED_LIBRARY

        /**
         * Clang 直接编译模式可选的输出类型列表。
         * 不包含 DEX（Dalvik 字节码由 Java 编译模式处理）。
         */
        val CLANG_OUTPUTS: List<OutputType> = listOf(SHARED_LIBRARY, STATIC_LIBRARY, EXECUTABLE)
    }
}
