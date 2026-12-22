plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.wb.sohpercent"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.wb.sohpercent"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    // 入口类写在 java_init.list 里，不能让 R8 改名或移除
    buildTypes {
        release { isMinifyEnabled = false }
        debug { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // libxposed API 102：只参与编译，运行时由 LSPosed / Vector 框架提供
    compileOnly("io.github.libxposed:api:102.0.0")
}
