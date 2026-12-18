import java.util.Properties
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localProperties = Properties().apply {
    load(providers.fileContents(rootProject.layout.projectDirectory.file("local.properties"))
        .asText.orElse("").get().reader())
}

val amapAndroidKey = providers.gradleProperty("AMAP_ANDROID_KEY")
    .orElse(providers.environmentVariable("AMAP_ANDROID_KEY"))
    .orElse(localProperties.getProperty("amap.android.key", ""))

// 构建类型单独配置，避免调试环境覆盖发布地址。
fun backendUrl(key: String): String {
    val configured = providers.gradleProperty(key).orElse(providers.environmentVariable(key))
    val value = if (key == "TEST_BACKEND_BASE_URL") {
        requireNotNull(configured.orNull) { "测试构建必须指定 TEST_BACKEND_BASE_URL" }
    } else configured.orElse(localProperties.getProperty(key, "https://139.159.155.248")).get()
    val url = value.trim().trimEnd('/')
    val uri = URI(url)
    require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null && uri.rawPath.isEmpty()) {
        "$key 必须为 HTTPS 服务根地址"
    }
    return "\"$url\""
}

android {
    namespace = "com.campus"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.campus"
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"

        manifestPlaceholders["AMAP_ANDROID_KEY"] = amapAndroidKey.get()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 同时提供单架构包和通用包，保持版本号与签名策略一致。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    // APK 内压缩 JNI 库，安装时由系统解压当前设备所需架构。
    packaging {
        jniLibs.useLegacyPackaging = true
    }

    buildTypes {
        debug {
            val testServer = providers.gradleProperty("testBackend").orNull == "true"
            val key = if (testServer) "TEST_BACKEND_BASE_URL" else "DEBUG_BACKEND_BASE_URL"
            buildConfigField("String", "BACKEND_BASE_URL", backendUrl(key))
        }
        release {
            buildConfigField("String", "BACKEND_BASE_URL", backendUrl("RELEASE_BACKEND_BASE_URL"))
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("com.amap.api:3dmap-location-search:11.3.100_loc11.3.000_sea9.8.1")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
