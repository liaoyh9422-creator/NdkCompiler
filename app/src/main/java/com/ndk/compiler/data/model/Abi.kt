package com.ndk.compiler.data.model

/**
 * Android 支持的 CPU 架构（ABI）。
 *
 * 每个 ABI 对应 NDK 工具链中的具体 clang 前缀，
 * 编译时根据最小 API 等级拼接成完整的可执行文件名。
 */
enum class Abi(
    val displayName: String,
    val arch: String,
    /** NDK clang 前缀（不含 API 等级后缀） */
    val clangPrefix: String,
    val triple: String,
    /** sysroot 下的架构目录名（用于 -isystem / -L 路径）。
     *  注意：32 位 ARM 的目录名是 arm-linux-androideabi（无 v7a），与 triple 不同。 */
    val sysrootArchDir: String
) {
    ARM64_V8A(
        displayName = "arm64-v8a",
        arch = "aarch64",
        clangPrefix = "aarch64-linux-android",
        triple = "aarch64-linux-android",
        sysrootArchDir = "aarch64-linux-android"
    ),
    ARMEABI_V7A(
        displayName = "armeabi-v7a",
        arch = "arm",
        clangPrefix = "armv7a-linux-androideabi",
        triple = "armv7a-linux-androideabi",
        sysrootArchDir = "arm-linux-androideabi"
    );

    /**
     * 根据最小 API 等级生成 NDK clang 可执行文件名。
     * 例：arm64-v8a + API 24 → aarch64-linux-android24-clang
     */
    fun clangExecutable(minApi: Int): String = "${clangPrefix}${minApi}-clang"

    /**
     * 根据最小 API 等级生成 NDK clang++ 可执行文件名（C++ 编译）。
     */
    fun clangPlusPlusExecutable(minApi: Int): String = "${clangPrefix}${minApi}-clang++"

    companion object {
        val DEFAULT = ARM64_V8A
    }
}
