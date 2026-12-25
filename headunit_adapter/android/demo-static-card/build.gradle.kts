plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.wulingcluster.demo.staticcard"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.wulingcluster.demo.staticcard"
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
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
    implementation(project(":cluster-sdk"))
    testImplementation("junit:junit:4.13.2")
}
