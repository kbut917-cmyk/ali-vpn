/*
 * Vendored from ics-openvpn (https://github.com/schwabe/ics-openvpn, GPLv3)
 * at commit 406ca60 ("Allow inline files in custom connection setting").
 *
 * Adapted for Ali VPN: converted from an application module to a library
 * module, OpenVPN 2.x only (no OpenVPN3/SWIG — the ovpn3 native code and the
 * fmt/asio/mbedtls submodules were removed), skeleton flavor sources merged
 * into main. Only the VPN core is used: VpnProfile/ConfigParser for parsing
 * .ovpn configs, VPNLaunchHelper to start OpenVPNService, VpnStatus to
 * observe connection state. No ics-openvpn UI is used.
 */

plugins {
    alias(libs.plugins.android.library)
}

android {
    buildFeatures {
        aidl = true
        buildConfig = true
    }
    namespace = "de.blinkt.openvpn"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        // NOTE: no targetSdk here — library modules do not have targetSdk in
        // defaultConfig (only the app module sets it); it caused an
        // "Unresolved reference 'targetSdk'" script compilation error.
        // OpenVPN 2.x only. VpnProfile.doUseOpenVPN3() returns false when
        // this is false, so the OpenVPN2 management thread is used.
        buildConfigField("boolean", "openvpn3", "false")
        buildConfigField("String", "FLAVOR", "\"\"")
        // No product flavors in this library build, so BuildConfig.FLAVOR
        // is not generated; define it as empty so the two skeleton checks
        // (NativeUtils, StatusListener) compile and evaluate to false.
        externalNativeBuild {
            cmake {
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = File("${projectDir}/src/main/cpp/CMakeLists.txt")
        }
    }

    sourceSets {
        getByName("main") {
            // The OpenVPN pie executables are copied here by CMake
            // (see CMakeLists.txt POST_BUILD) and loaded as assets by
            // VPNLaunchHelper.writeMiniVPNBinary().
            assets.directories.add("build/ovpnassets")
        }
    }

    compileOptions {
        targetCompatibility = JavaVersion.VERSION_17
        sourceCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.core.ktx)
}
