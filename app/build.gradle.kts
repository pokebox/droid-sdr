import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 签名信息放在 keystore.properties（已在 .gitignore 里），密码不进仓库。
// 文件不存在时照常构建未签名包，不至于因为缺密钥就编译不了。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use { load(it) }
    }
}

// 高德地图 Key 放在 local.properties（本机配置，不入库），经 BuildConfig 注入。
// 缺失时留空 —— 地图底图出不来，但构建与其余功能不受影响。
val localPropsFile = rootProject.file("local.properties")
val localProps = Properties().apply {
    if (localPropsFile.exists()) {
        FileInputStream(localPropsFile).use { load(it) }
    }
}
val amapKey: String = localProps.getProperty("amap.key")?.trim().orEmpty()

android {
    namespace = "cn.pokebox.droidsdr"
    compileSdk = 35

    defaultConfig {
        applicationId = "cn.pokebox.droidsdr"
        minSdk = 26
        targetSdk = 35
        versionCode = 105
        versionName = "1.1.1"

        ndk {
            // 依赖 kit 只提供 arm64-v8a，其余 ABI 构建必然失败
            abiFilters += "arm64-v8a"
        }

        buildConfigField("String", "AMAP_KEY", "\"$amapKey\"")

        // 高德 SDK 从 AndroidManifest 的 meta-data 读 Key，这里把占位符替换成实际值。
        manifestPlaceholders["amapApiKey"] = amapKey
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // minSdk 26，v1(JAR) 用不上；v2 + v3 都签。
                // 开 v3 是为了以后万一要轮换密钥时还能平滑升级——
                // 只有 v2 的话，换 key 只能卸载重装。
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            // debug 也用同一把正式 key：否则 debug 包（debug keystore）和 release 包
            // （正式 keystore）签名不同，装过其中一个就装不了另一个，
            // 每次切换都要卸载重装、丢数据。
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // AGP 8 起 BuildConfig 默认关闭，需要显式打开才能用 buildConfigField
        buildConfig = true
    }

    packaging {
        // 原生模块与依赖库由 P2 阶段接入，先声明避免压缩破坏 .so
        jniLibs.useLegacyPackaging = true
    }

    // native 宿主是可选构建：没编译出 libsdrpp_core.so 时不能拖垮 UI 构建。
    // 需要时用 ./gradlew assembleDebug -PwithNative 开启，
    // 前提是先跑 tools/build_native.sh 生成 android_build/native/arm64-v8a。
    if (project.hasProperty("withNative")) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
        defaultConfig {
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DANDROID_STL=c++_shared",
                        "-DSDRPP_HEADLESS=1"
                    )
                }
            }
        }
    }
}

dependencies {
    // 高德 2D 地图 SDK：纯 Java，0.62 MB。jar 不进仓库，用 tools/fetch_amap_sdk.sh 获取。
    implementation(files("libs/amap3dmap-11.3.100.jar"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-window-size-class")
    implementation("androidx.compose.material:material-icons-extended")

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}
