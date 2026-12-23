package com.ndk.compiler.ndk.build

/**
 * ECJ classpath 系统属性管理工具。
 *
 * ECJ (Eclipse Compiler for Java) 在收集 classpath 时，会从以下系统属性获取路径：
 *
 * 1. 未指定 -classpath 时 → 读 java.class.path
 * 2. 未指定 -extdirs 时 → 读 java.ext.dirs
 * 3. 未指定 -endorseddirs 时 → 读 java.endorsed.dirs
 * 4. 未指定 -bootclasspath 且 JDK<9 时 → 读 sun.boot.class.path 等
 *
 * 在 Android 上，这些属性包含 /apex/com.android.art/lib/ 下的 .so 等文件路径，
 * ECJ 的 FileSystem 会尝试将 .so 当作 jar 打开，导致大量
 * "zip END header not found" 错误。
 *
 * 通过在 ECJ 编译前清除这些属性，编译后恢复，可以从根本上避免错误。
 * 清除后 ECJ 会回退到扫描 java.home/lib 目录下的 .jar 文件（而非 .so）。
 */
object ClasspathUtils {

    /**
     * 需要清除的 classpath 相关系统属性列表。
     */
    private val classpathSystemProperties = listOf(
        "java.class.path",
        "sun.boot.class.path",
        "vm.boot.class.path",
        "org.apache.harmony.boot.class.path",
        "java.ext.dirs",
        "java.endorsed.dirs"
    )

    /**
     * 清除所有 classpath 相关系统属性。
     *
     * 在 ECJ 编译前调用，编译后用 [restoreClasspathSystemProperties] 恢复。
     *
     * @return 被清除的属性快照（属性名 → 原始值），用于恢复
     */
    fun clearClasspathSystemProperties(): Map<String, String> {
        val saved = mutableMapOf<String, String>()
        for (key in classpathSystemProperties) {
            val value = System.getProperty(key)
            if (value != null) {
                saved[key] = value
                System.clearProperty(key)
            }
        }
        return saved
    }

    /**
     * 恢复被 [clearClasspathSystemProperties] 清除的系统属性。
     *
     * @param saved [clearClasspathSystemProperties] 返回的属性快照
     */
    fun restoreClasspathSystemProperties(saved: Map<String, String>) {
        for ((key, value) in saved) {
            System.setProperty(key, value)
        }
    }
}
