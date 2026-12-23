import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

val keystoreProperties = Properties()
val keystorePropertiesFile = rootProject.file("keystore.properties")
if (keystorePropertiesFile.isFile) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

fun signingValue(envName: String, propName: String): String? =
    System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }
        ?: keystoreProperties.getProperty(propName)?.trim()?.takeIf { it.isNotEmpty() }

val releaseStoreFile = signingValue("RELEASE_STORE_FILE", "storeFile")
    ?.let { rootProject.file(it) }
    ?.takeIf { it.isFile }

android {
    namespace = "com.ndk.compiler"
    compileSdk = 34
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.ndk.compiler"
        minSdk = 24
        targetSdk = 28
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        ndk {
            // 本应用自身打包的 ABI（仅应用本体，与用户编译目标无关）
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingValue("RELEASE_STORE_PASSWORD", "storePassword")
                keyAlias = signingValue("RELEASE_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("RELEASE_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 有正式发布密钥时使用 release 签名；本地未配置时回退 debug 签名。
            signingConfig = if (releaseStoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            // 不启用 R8：收缩 + 混淆 + 优化，减小 APK 体积
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // 排除 ECJ 的 javax.tools.JavaCompiler 服务文件：
            // 应用仅使用批处理编译器（batch.Main），不使用 JSR-199 SPI。
            // 该文件引用的 EclipseCompiler 类在精简环境中可能缺失，导致 R8 报错。
            excludes += "META-INF/services/javax.tools.JavaCompiler"
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    // Apache Commons Compress + tukaani xz：纯 Java 解压 tar.xz，无需系统 tar/xz 命令
    implementation(libs.commons.compress)
    implementation(libs.tukaani.xz)

    // Eclipse Compiler for Java (ECJ)：在设备上编译 Java 源码为 .class
    // 3.36.0 支持 Java 21，且可在 Android 运行时上运行（不依赖 Runtime$Version 等 JDK 9+ 类）
    // 注意：3.46.0 会引用 java.lang.Runtime$Version（JDK 9+），Android 上不存在，导致崩溃
    implementation("org.eclipse.jdt:ecj:3.36.0")
    // R8/D8：将 .class 转换为 Android Dalvik 字节码 (.dex)
    implementation("com.android.tools:r8:8.3.37")

    debugImplementation(libs.androidx.ui.tooling)
}
