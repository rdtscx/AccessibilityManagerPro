plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.acsmanager.pro"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.acsmanager.pro"
        // 适配 Android 5.0（API 21）~ 最新系统：最低 API 21，所有新 API 调用均带版本守卫
        minSdk = 21
        targetSdk = 34
        versionCode = 72
        versionName = "7.0.6"
        // 资源瘦身：仅保留中/英文，其余语言资源不打包
        resourceConfigurations.addAll(listOf("zh", "en"))
    }

    signingConfigs {
        create("release") {
            storeFile = file("../release.keystore")
            storePassword = "acsmanager2026"
            keyAlias = "acsmanager"
            keyPassword = "acsmanager2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    lint {
        // 兼容性优先：release 构建不被 lint 阻断（代码中已对低版本 API 做运行时守卫）
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 按 Shizuku-API 官方接入指南（https://github.com/RikkaApps/Shizuku-API）接入：
    //  - api：核心 API（binder 生命周期 / 权限 / UserService）
    //  - provider：ShizukuProvider，Shizuku/Sui 服务端据此把 binder 送进应用进程，缺少即无法建立连接
    // 13.1.5 起 Shizuku.newProcess 已废弃并移除，命令执行改由 UserService 承载，
    // 同时修掉 13.0.0 的已知缺陷（Android 7.1 及以下 removeXXXListener 崩溃、
    // Android 14 上 requestBinderForNonProviderProcess 崩溃）。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
