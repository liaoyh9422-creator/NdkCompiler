package com.ndk.compiler.data.model

/**
 * 编译任务的生命周期状态。
 */
enum class TaskStatus(val displayName: String) {
    PENDING("等待中"),
    QUEUED("已入队"),
    COMPILING("编译中"),
    SUCCESS("成功"),
    FAILED("失败"),
    CANCELED("已取消");

    val isFinished: Boolean
        get() = this == SUCCESS || this == FAILED || this == CANCELED

    val isRunning: Boolean
        get() = this == COMPILING
}

/**
 * 编译语言的类型。
 */
enum class SourceLanguage(val displayName: String, val fileExtension: String) {
    C("C 语言", "c"),
    CPP("C++", "cpp"),
    ASSEMBLY("汇编", "S"),
    JAVA("Java", "java");

    companion object {
        /**
         * 支持语法检查的文件后缀集合（C / C++ / 头文件 / Java）。
         * .txt、.cmake、.json 等非源码文件不在此集合中，不会触发语法检查。
         */
        private val SYNTAX_CHECKABLE_EXTENSIONS = setOf(
            "c", "cpp", "cc", "cxx", "c++", "h", "hpp", "java"
        )

        /**
         * 汇编源文件后缀集合（大写 .S 会经 C 预处理器，小写 .s 不经预处理器）。
         */
        private val ASSEMBLY_EXTENSIONS = setOf("s", "S", "asm")

        fun fromFileName(fileName: String): SourceLanguage {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "c" -> C
                "cpp", "cc", "cxx", "c++" -> CPP
                "h", "hpp" -> CPP // 头文件默认按 C++ 处理
                "s", "asm" -> ASSEMBLY
                "java" -> JAVA
                else -> C
            }
        }

        /**
         * 判断文件是否为汇编源文件（保留原大小写以区分 .S / .s）。
         */
        fun isAssemblyFile(fileName: String): Boolean {
            val ext = fileName.substringAfterLast('.', "")
            return ext in ASSEMBLY_EXTENSIONS || ext.lowercase() in ASSEMBLY_EXTENSIONS
        }

        /**
         * 判断文件是否需要语法检查。
         *
         * 仅 C / C++ / 头文件 / Java 源码文件返回 true，
         * .txt、.cmake、.json、.xml 等非源码文件返回 false。
         */
        fun isSyntaxCheckable(fileName: String): Boolean {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return ext in SYNTAX_CHECKABLE_EXTENSIONS
        }
    }
}
