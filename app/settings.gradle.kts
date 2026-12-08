pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ali-vpn"

include(":app")
include(":tunnel")
project(":tunnel").projectDir = file("../upstream/tunnel")
include(":openvpn")
project(":openvpn").projectDir = file("../upstream/openvpn")
