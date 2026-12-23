# ============================================================
# NdkCompiler ProGuard / R8 规则
# ============================================================

# ---------- 通用 ----------
-keep class kotlin.Metadata { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn kotlin.Cloneable$DefaultImpls

# ---------- sora-editor ----------
-keep class io.github.rosemoe.sora.** { *; }
-keep class org.eclipse.tm4e.** { *; }

# ---------- ECJ（设备上编译 Java 源码）----------
# 保留 ECJ 核心编译器类（批处理编译器入口 + AST + 查找器）
-keep class org.eclipse.jdt.** { *; }
-keep class org.eclipse.jdt.internal.compiler.** { *; }
-keep class org.eclipse.jdt.core.compiler.** { *; }

# ECJ 引用了大量 Android 上不存在的 JDK API，应用仅使用批处理编译器核心，
# 不使用 javax.tools (JSR-199)、APT 注解处理、Ant 集成等功能，安全忽略。
-dontwarn javax.annotation.processing.**
-dontwarn javax.lang.model.**
-dontwarn javax.tools.**
-dontwarn org.apache.tools.ant.**

# ECJ 的 javax.tools (JSR-199) SPI 实现类 EclipseCompiler 在运行时可能缺失，
# 但 META-INF/services/javax.tools.JavaCompiler 服务文件仍引用它。
# R8 full mode 会将此缺失类视为错误，需显式忽略。
-dontwarn org.eclipse.jdt.internal.compiler.tool.**

# ---------- R8/D8（.class → .dex 转换）----------
-keep class com.android.tools.r8.** { *; }
-keep class com.android.tools.smali.** { *; }
-dontwarn com.android.tools.r8.**
-dontwarn com.android.tools.smali.**
-dontwarn org.objectweb.asm.**
-dontwarn com.google.common.**

# ---------- Apache Commons Compress ----------
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**

# ---------- Kotlinx Serialization ----------
-keepattributes *Annotation*
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
