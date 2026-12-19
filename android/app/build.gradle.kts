plugins {
    id("com.android.application")
}

android {
    namespace = "io.conah.mta"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.conah.mta"
        minSdk = 31          // Android 12
        targetSdk = 36       // Android 16；Android 17 上按向后兼容运行
        versionCode = 10
        versionName = "0.4.2"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// 不依赖任何第三方库：只用 Android 平台 API + Kotlin 标准库
dependencies {
}
