# {{NAME}} (Java 基础项目)

一个简单的 Java HelloWorld 程序，在设备上编译为 dex 字节码。

## 编译
1. 构建方式选择「Java 编译 (ECJ+D8)」
2. 选择 HelloWorld.java 源文件
3. 点击「编译为 DEX」

## 说明
- 使用 Eclipse Compiler (ECJ) 编译 Java 源码
- 使用 D8 将 .class 转换为 Dalvik 字节码 (.dex)
- 支持第三方 jar 包（在编译配置中添加）