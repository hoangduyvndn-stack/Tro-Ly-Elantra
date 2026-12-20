import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "vn.duy.trolygiongnoi"
    compileSdk = 36

    defaultConfig {
        applicationId = "vn.duy.trolygiongnoi"
        minSdk = 31
        targetSdk = 36
        versionCode = 5
        versionName = "0.5.0"
        buildConfigField("String", "CONFIG_URL", "\"https://raw.githubusercontent.com/hoangduyvndn-stack/Tro-Ly-Elantra/main/config.json\"")
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("release") {
            // Khoá ký nằm ngoài kho mã (không đưa lên GitHub): keystore.properties + release.jks
            val props = Properties()
            rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { props.load(it) }
            storeFile = file(props.getProperty("storeFile", "release.jks"))
            storePassword = props.getProperty("storePassword", System.getenv("KS_PASS") ?: "")
            keyAlias = props.getProperty("keyAlias", "trolygiongnoi")
            keyPassword = props.getProperty("keyPassword", System.getenv("KS_PASS") ?: "")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = false } }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("androidx.core:core:1.15.0")
}
dependencies { testImplementation("junit:junit:4.13.2") }
