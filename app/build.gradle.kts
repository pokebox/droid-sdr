plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "org.sdrpp.nativeapp"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.sdrpp.nativeapp"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "2.0.0-native"

        ndk {
            // 依赖 kit 只提供 arm64-v8a，其余 ABI 构建必然失败
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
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
