# {{NAME}} (JNI 模板)

JNI 共享库模板，包含 native 方法和 Java 调用示例。

## 编译
构建方式选择「CMake 构建」，构建文件目录指向本项目，点击编译。
产物：lib{{LIB_NAME}}.so

## 使用
将 .so 放入 Android 项目的 jniLibs 目录，参考 NativeLib.java 调用。