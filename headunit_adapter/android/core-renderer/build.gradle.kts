plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// The default build remains offline-capable. Explicit "restart" builds fail fast if
// preparation was skipped, so a performance run cannot silently test the wrong encoder.
val jpegRoot = providers.gradleProperty("clusterTurboDir").orNull?.let(::file)
    ?: rootProject.file("build/jpeg-comparison")
val turboReady = listOf("notices/README.ijg", "notices/LICENSE.md", "notices/NOTICE.txt",
    "turbojpeg.h", "arm64-v8a/libturbojpeg.a", "armeabi-v7a/libturbojpeg.a")
    .all { jpegRoot.resolve(it).isFile }
val nativeArm = !providers.gradleProperty("emulatorAbi").isPresent
val jpegMode = providers.gradleProperty("clusterJpeg").orNull
    ?: if (nativeArm && turboReady) "restart" else "android"
require(jpegMode in listOf("android", "restart", "yuv", "rgba"))
if (jpegMode != "android") {
    require(nativeArm && turboReady) {
        "Run tools/prepare-jpeg.sh for ARM, or use -PclusterJpeg=android"
    }
}
logger.lifecycle("Cluster JPEG encoder: $jpegMode")

android {
    if (jpegMode != "android") sourceSets["main"].assets.srcDir("$jpegRoot/notices")
    namespace = "org.wulingcluster.renderer"
    compileSdk = 34
    ndkVersion = "26.1.10909125"

    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("junit:junit:4.13.2")
    testImplementation("junit:junit:4.13.2")
    api(project(":cluster-sdk"))
    api(project(":core-protocol"))
    api(project(":core-theme"))
    implementation("androidx.core:core-ktx:1.13.1")
}
