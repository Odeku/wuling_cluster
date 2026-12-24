plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

val jpegMode = providers.gradleProperty("clusterJpeg").orElse("android").get()
require(jpegMode in listOf("android", "yuv", "rgba"))
val jpegRoot = providers.gradleProperty("clusterTurboDir").orNull
if (jpegMode != "android") {
    require(jpegRoot != null && file("$jpegRoot/notices/README.ijg").isFile()) {
        "Run tools/prepare-jpeg.sh and set -PclusterTurboDir to its output directory"
    }
}

android {
    if (jpegMode != "android") sourceSets["main"].assets.srcDir("$jpegRoot/notices")
    namespace = "org.wulingcluster.renderer"
    compileSdk = 34
    ndkVersion = "26.1.10909125"

    defaultConfig {
        minSdk = 28
        ndk {
            abiFilters += if (providers.gradleProperty("emulatorAbi").isPresent) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DCLUSTER_JPEG=$jpegMode"
                if (jpegMode != "android") arguments += "-DCLUSTER_TURBO_DIR=$jpegRoot"
                cppFlags += listOf("-O3", "-std=c++17")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    api(project(":cluster-sdk"))
    api(project(":core-protocol"))
    api(project(":core-theme"))
    implementation("androidx.core:core-ktx:1.13.1")
}
