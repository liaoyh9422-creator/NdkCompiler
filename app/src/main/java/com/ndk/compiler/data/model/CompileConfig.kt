package com.ndk.compiler.data.model

/**
 * 构建方式。
 *
 * - [CLANG]：直接调用 clang/clang++ 编译源文件
 * - [CMAKE]：使用 CMake + Ninja 构建系统，基于 CMakeLists.txt
 * - [NDK_BUILD]：使用 ndk-build 构建系统，基于 Android.mk / Application.mk
 * - [JAVAC]：使用 ECJ 编译 Java 源码 + D8 转换为 dex 字节码
 */
enum class BuildMethod(val displayName: String, val description: String) {
    CLANG("Clang 直接编译", "使用 clang/clang++ 直接编译，支持 .so/.a/可执行文件"),
    CMAKE("CMake 构建", "使用 cmake + ninja 基于 CMakeLists.txt 构建，需安装 SDK"),
    NDK_BUILD("ndk-build 构建", "使用 ndk-build 基于 Android.mk / Application.mk 构建"),
    AUTOTOOLS("Autotools 构建", "使用 ./configure --host && make 构建，支持 zlib/libcurl/libpng 等经典 C 库"),
    PERL_CONFIGURE("Perl Configure", "使用 perl Configure <target> && make 构建，支持所有基于 Perl Configure 脚本的项目"),
    MESON("Meson 构建", "使用 meson + ninja 构建，自动生成交叉编译配置文件"),
    MAKE("Makefile 构建", "注入交叉编译环境后调用 make，支持纯 Makefile 工程"),
    JAVAC("Java 编译 (ECJ+D8)", "使用 Eclipse 编译器编译 Java，D8 转换为 dex，支持第三方 jar"),
    JNI("JNI 混合编译", "同时编译 C/C++ (→.so) 和 Java (→.dex)，适用于 JNI 项目");

    companion object {
        val DEFAULT = CLANG

        /** 所有 C/C++ 构建方式（不含 Java/JNI） */
        val C_CPP_METHODS: List<BuildMethod> = listOf(CLANG, CMAKE, NDK_BUILD, AUTOTOOLS, PERL_CONFIGURE, MESON, MAKE)
    }
}

/**
 * 编译优化级别。
 */
enum class OptimizationLevel(val flag: String, val displayName: String) {
    NONE("-O0", "无优化 (-O0)"),
    SIZE("-Os", "优化体积 (-Os)"),
    FAST("-O2", "优化速度 (-O2)"),
    FASTEST("-O3", "最高优化 (-O3)");

    companion object {
        val DEFAULT = SIZE
    }
}

/**
 * C 语言标准版本。
 */
enum class CStandard(val flag: String, val displayName: String) {
    DEFAULT("", "默认 (gnu11)"),
    C11("-std=c11", "C11"),
    C17("-std=c17", "C17"),
    GNU11("-std=gnu11", "GNU11"),
    GNU17("-std=gnu17", "GNU17")
}

/**
 * C++ 语言标准版本。
 */
enum class CppStandard(val flag: String, val cmakeValue: String, val displayName: String) {
    DEFAULT("", "", "默认"),
    CPP14("-std=c++14", "14", "C++14"),
    CPP17("-std=c++17", "17", "C++17"),
    CPP20("-std=c++20", "20", "C++20"),
    CPP23("-std=c++2b", "23", "C++23 (实验)");

    companion object {
        val DEFAULT = CPP17
    }
}

/**
 * 编译警告级别。
 */
enum class WarningLevel(val flags: String, val displayName: String) {
    NONE("-w", "关闭警告 (-w)"),
    DEFAULT("-Wall", "基础警告 (-Wall)"),
    EXTRA("-Wall -Wextra", "扩展警告 (-Wall -Wextra)"),
    ERROR("-Wall -Wextra -Werror", "警告视为错误 (-Werror)")
}

/**
 * Sanitizer 类型（运行时内存/未定义行为检测）。
 *
 * 注意：ASan 在 Android 上要求 minApi >= 21（arm64）且需在支持 ASan 的 NDK 上使用。
 */
enum class Sanitizer(val cflags: String, val cmakeValue: String, val displayName: String) {
    NONE("", "", "不启用"),
    ADDRESS("-fsanitize=address -fno-omit-frame-pointer", "address", "AddressSanitizer (内存越界)"),
    UNDEFINED("-fsanitize=undefined", "undefined", "UndefinedBehaviorSanitizer"),
    THREAD("-fsanitize=thread", "thread", "ThreadSanitizer"),
    MEMORY("-fsanitize=memory -fno-omit-frame-pointer -fsanitize-memory-track-origins", "memory", "MemorySanitizer");

    companion object {
        val DEFAULT = NONE
    }
}

/**
 * 单个编译任务的完整配置。
 *
 * 支持多种构建方式，字段按构建方式分组。
 */
data class CompileConfig(
    /** 构建方式 */
    val buildMethod: BuildMethod = BuildMethod.DEFAULT,
    /** 输出类型（仅 CLANG 方式有效） */
    val outputType: OutputType = OutputType.DEFAULT,
    /** 目标 ABI */
    val abi: Abi = Abi.DEFAULT,
    /** 最小 API 等级（Android 系统版本） */
    val minApi: Int = 24,
    /** 源码语言 */
    val language: SourceLanguage = SourceLanguage.C,
    /** 优化级别 */
    val optimization: OptimizationLevel = OptimizationLevel.DEFAULT,
    /** C 语言标准 */
    val cStandard: CStandard = CStandard.DEFAULT,
    /** C++ 语言标准 */
    val cppStandard: CppStandard = CppStandard.DEFAULT,
    /** 警告级别 */
    val warningLevel: WarningLevel = WarningLevel.DEFAULT,
    /** Sanitizer */
    val sanitizer: Sanitizer = Sanitizer.NONE,
    /** 是否生成位置无关代码（动态库必需） */
    val fPIC: Boolean = true,
    /** 是否生成共享库（.so）—— 仅在 outputType 为 SHARED_LIBRARY 时生效 */
    val shared: Boolean = true,
    /** 额外编译参数（用户自定义，空格分隔） */
    val extraFlags: String = "",
    /** 自定义头文件搜索路径列表 */
    val includePaths: List<String> = emptyList(),
    /** 库搜索路径列表 */
    val libraryPaths: List<String> = emptyList(),
    /** 需要链接的库列表（不带 -l 前缀） */
    val linkLibraries: List<String> = emptyList(),
    /** 需要链接的静态库 (.a) 文件路径列表（直接传递给链接器） */
    val staticLibraries: List<String> = emptyList(),
    /** 预构建库文件路径列表（.so / .a，跨构建方式工作流：先构建依赖库再加入此处链接） */
    val prebuiltLibraries: List<String> = emptyList(),
    /** 预编译头文件路径（启用后加快大型项目重复编译） */
    val pchHeader: String = "",
    /** C++ 标准库类型 */
    val cppStl: CppStl = CppStl.CXX_SHARED,
    /** 输出文件名（不含路径，如 libtest.so） */
    val outputName: String = "libnative.so",
    /** 自定义输出目录路径（为空时使用默认） */
    val outputDirectory: String = "",
    /** 是否生成调试符号 */
    val debugSymbols: Boolean = false,
    /** 项目源码目录路径，作为编译器的工作目录。 */
    val projectDir: String = "",
    /** 当前项目名（用于把产物导出到 下载/NdkCompiler/<项目名>/） */
    val projectName: String = "",
    // ---------- CMake 专用字段 ----------

    /** 构建文件所在目录（包含 CMakeLists.txt 的目录）。
     *  为空时使用 [projectDir]。 */
    val buildFileDir: String = "",
    /** CMake 额外参数（-D 形式，空格分隔，如 "-DBUILD_SHARED_LIBS=ON"） */
    val cmakeArguments: String = "",
    /** CMake 构建目标（为空时构建默认目标 all；如 "mylib" 只构建指定 target） */
    val cmakeTarget: String = "",
    /** 是否在 ninja 构建后执行 install（安装到 --prefix 指定目录，便于收集产物） */
    val enableCmakeInstall: Boolean = false,
    // ---------- ndk-build 专用字段 ----------

    /** ndk-build 构建目录（包含 Android.mk 的目录）。为空时使用 [projectDir]。
     *  Application.mk 可选，缺失时使用配置中的 abi/minApi/cppStl。 */
    val ndkBuildFileDir: String = "",
    /** ndk-build 额外参数（如 "NDK_APPLICATION_MK=Application.mk APP_PLATFORM=android-24"） */
    val ndkBuildArguments: String = "",
    // ---------- Java/Dex 专用字段 ----------

    /** 第三方 jar 包路径列表（classpath 中加入这些 jar，编译 dex 时一并打入） */
    val jarLibraries: List<String> = emptyList(),
    /** Java 源码兼容性版本（如 "8"、"11"），传给 ECJ 的 -source/-target */
    val javaSourceVersion: String = "8",
    /** 是否将第三方 jar 包中的类打包到 dex 中（默认 true）。
     *  true: jar 中的类会被打入 dex，运行时自包含（dex 较大）
     *  false: jar 仅用于编译期类型解析，运行时需自行确保依赖可用（dex 较小） */
    val includeJarClasses: Boolean = true,
    // ---------- Autotools / Make / Meson / PerlConfigure 专用字段 ----------

    /** configure 脚本额外参数（如 "--enable-shared --disable-static"） */
    val configureArguments: String = "",
    /** make 额外参数（如 "V=1"） */
    val makeArguments: String = "",
    /** meson 额外参数（如 "-Ddefault_library=shared"） */
    val mesonArguments: String = "",
    /** make 目标（如 "install" 或空表示默认目标） */
    val makeTarget: String = "",
    /** make 并行任务数（<=0 表示自动按设备 CPU 核数） */
    val makeJobs: Int = 0,
    /** Perl Configure 目标（如 "android-arm64"）。
     *  为空时根据 ABI 自动推断（arm64-v8a→android-arm64, armeabi-v7a→android-arm）。
     *  通用设计：适用于所有基于 perl Configure 脚本的项目，不绑定特定项目。 */
    val perlConfigureTarget: String = "",
    // ---------- 链接控制 ----------

    /** soname（共享库的 DT_SONAME，如 "libtest.so.1"） */
    val soname: String = "",
    /** 版本脚本文件路径（-Wl,--version-script=xxx） */
    val versionScriptPath: String = "",
    /** 是否在编译后自动 strip 调试符号 */
    val enableStrip: Boolean = false,
    /** 是否启用 LTO（链接时优化） */
    val enableLto: Boolean = false,
    /** 是否启用 pkg-config 自动解析依赖库的编译/链接参数 */
    val enablePkgConfig: Boolean = false,
    /** 符号可见性控制（-fvisibility=hidden / default） */
    val visibility: String = "",
    /** 是否在构建前清理所有构建缓存（临时构建目录 + 源码目录构建产物） */
    val cleanBeforeBuild: Boolean = false,
    /** 是否对可执行文件注入无缓冲头文件（确保 printf 提示即时显示，仅 Clang 可执行模式） */
    val enableNobufHeader: Boolean = true,
    // ---------- 依赖管理 ----------

    /** pkg-config 包名列表（自动解析 -I/-L/-l 参数，所有 C/C++ 构建方式有效） */
    val pkgConfigPackages: List<String> = emptyList(),
    /** 是否启用链接时依赖自动解析（读取 ELF DT_NEEDED，自动添加传递依赖，所有 C/C++ 构建方式有效） */
    val enableLinkDependencyResolution: Boolean = false,
    /** 是否启用增量构建（仅编译变更的源文件，复用缓存的 .o 文件） */
    val enableIncrementalBuild: Boolean = false,
)

/**
 * C++ 标准库链接方式。
 *
 * NDK 使用 libc++（非 libstdc++），因此必须通过 `-stdlib=libc++` 指定，
 * `-static-libstdc++` 是 GCC 用法，clang 会报 `unknown argument`。
 */
enum class CppStl(val cxxFlags: String, val cmakeValue: String, val displayName: String) {
    NONE("", "none", "不链接 STL"),
    CXX_STATIC("-stdlib=libc++ -static-libc++", "c++_static", "静态链接 libc++"),
    CXX_SHARED("-stdlib=libc++", "c++_shared", "动态链接 libc++"),
    SYSTEM("-stdlib=libc++", "system", "系统默认");

    companion object {
        val DEFAULT = CXX_SHARED
    }
}
