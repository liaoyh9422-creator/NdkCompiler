# {{NAME}} (ndk-build 共享库)

使用 ndk-build 构建系统，基于 Android.mk + Application.mk 构建 lib{{LIB_NAME}}.so 共享库。

## 编译
1. 构建方式选择「ndk-build 构建」
2. 构建文件目录指向本项目（包含 jni/ 子目录的目录）
3. 点击编译

## 说明
- jni/Android.mk 定义模块名、源文件和编译选项
- jni/Application.mk 定义 ABI、平台版本和 STL
- 编译配置中的 ABI/平台/STL 会通过命令行参数覆盖 Application.mk