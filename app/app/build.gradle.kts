plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.ali.vpn"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.ali.vpn"
        minSdk = 26
        targetSdk = 36
        versionCode = 11
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Consistent signing key: every build (v10+) is signed with the same
    // Ali VPN keystore (kept as GitHub secrets, never committed), so a new
    // version installs cleanly over the old one. Without this, each GitHub
    // runner auto-generates a different debug key and updates are rejected
    // with a signature mismatch — which is why v9 could not replace v8.
    // Locally (no env vars) the default debug keystore is used.
    signingConfigs {
        create("aliVpn") {
            val ksFile = file("ali-vpn-release.p12")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("ALI_VPN_STORE_PASS")
                keyAlias = System.getenv("ALI_VPN_KEY_ALIAS") ?: "ali-vpn"
                keyPassword = System.getenv("ALI_VPN_KEY_PASS")
            }
        }
    }

    buildTypes {
        debug {
            // Only use the consistent Ali VPN key when it exists (CI);
            // locally the default debug keystore is used.
            if (file("ali-vpn-release.p12").exists()) {
                signingConfig = signingConfigs.getByName("aliVpn")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":tunnel"))
    implementation(project(":openvpn"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.google.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
