import java.io.File
import java.util.Properties
import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

private fun loadPropsIfExists(file: File): Properties = Properties().apply {
    if (file.isFile && file.canRead()) {
        file.inputStream().use { load(it) }
    }
}

private fun isTruthyFlag(raw: String?): Boolean = raw?.trim().equals("true", ignoreCase = true)

private fun resolveFilePath(raw: String, baseDir: File): File {
    val f = File(raw)
    return if (f.isAbsolute) f else File(baseDir, raw)
}

val rootLocalFile = rootProject.file("local.properties")
val appLocalFile = project.file("local.properties")
val rootLocalProps = loadPropsIfExists(rootLocalFile)
val appLocalProps = loadPropsIfExists(appLocalFile)

val configuredNdkVersion =
    providers.gradleProperty("cluster.ndkVersion").orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: appLocalProps.getProperty("cluster.ndkVersion")?.trim()?.takeIf { it.isNotEmpty() }
        ?: rootLocalProps.getProperty("cluster.ndkVersion")?.trim()?.takeIf { it.isNotEmpty() }
        ?: "26.1.10909125"

val requireExternalSigning =
    isTruthyFlag(providers.gradleProperty("cluster.requireExternalSigning").orNull) ||
        isTruthyFlag(providers.gradleProperty("cluster.requireLauncherSigning").orNull) ||
        isTruthyFlag(providers.environmentVariable("WULING_CLUSTER_REQUIRE_EXTERNAL_SIGNING").orNull)

val signDebugWithLauncher =
    isTruthyFlag(providers.gradleProperty("cluster.signDebugWithLauncher").orNull)

val externalPropsRawPath =
    providers.gradleProperty("cluster.signingPropsFile").orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: appLocalProps.getProperty("cluster.signingPropsFile")?.trim()?.takeIf { it.isNotEmpty() }
        ?: rootLocalProps.getProperty("cluster.signingPropsFile")?.trim()?.takeIf { it.isNotEmpty() }

val externalPropsBaseDir = when {
    providers.gradleProperty("cluster.signingPropsFile").orNull?.trim()?.isNotEmpty() == true -> rootProject.projectDir
    appLocalProps.getProperty("cluster.signingPropsFile")?.trim()?.isNotEmpty() == true -> project.projectDir
    else -> rootProject.projectDir
}

val externalPropsFile = externalPropsRawPath?.let { resolveFilePath(it, externalPropsBaseDir) }
if (requireExternalSigning && externalPropsFile != null && (!externalPropsFile.isFile || !externalPropsFile.canRead())) {
    throw GradleException(
        "External signing is required, but cluster.signingPropsFile does not exist or is not readable."
    )
}
val externalSigningProps = externalPropsFile?.let(::loadPropsIfExists) ?: Properties()

fun resolveSigningValue(
    envName: String,
    prefixedKey: String,
    bareKey: String,
): Pair<String, File>? {
    val fromEnv = providers.environmentVariable(envName).orNull?.trim()?.takeIf { it.isNotEmpty() }
    if (fromEnv != null) return fromEnv to rootProject.projectDir

    val fromExternal = (externalSigningProps.getProperty(prefixedKey) ?: externalSigningProps.getProperty(bareKey))
        ?.trim()?.takeIf { it.isNotEmpty() }
    if (fromExternal != null && externalPropsFile != null) {
        return fromExternal to (externalPropsFile.parentFile ?: rootProject.projectDir)
    }

    val fromAppLocal = appLocalProps.getProperty(prefixedKey)?.trim()?.takeIf { it.isNotEmpty() }
    if (fromAppLocal != null) return fromAppLocal to project.projectDir

    val fromRootLocal = rootLocalProps.getProperty(prefixedKey)?.trim()?.takeIf { it.isNotEmpty() }
    if (fromRootLocal != null) return fromRootLocal to rootProject.projectDir
    return null
}

val storeFileEntry = resolveSigningValue("WULING_CLUSTER_SIGN_STORE_FILE", "signing.storeFile", "storeFile")
val storePasswordEntry = resolveSigningValue("WULING_CLUSTER_SIGN_STORE_PASSWORD", "signing.storePassword", "storePassword")
val keyAliasEntry = resolveSigningValue("WULING_CLUSTER_SIGN_KEY_ALIAS", "signing.keyAlias", "keyAlias")
val keyPasswordEntry = resolveSigningValue("WULING_CLUSTER_SIGN_KEY_PASSWORD", "signing.keyPassword", "keyPassword")

val missingSigningFields = buildList {
    if (storeFileEntry == null) add("storeFile")
    if (storePasswordEntry == null) add("storePassword")
    if (keyAliasEntry == null) add("keyAlias")
    if (keyPasswordEntry == null) add("keyPassword")
}

val resolvedStoreFile = storeFileEntry?.let { (raw, baseDir) -> resolveFilePath(raw, baseDir) }
val storeFileValid = resolvedStoreFile != null && resolvedStoreFile.isFile && resolvedStoreFile.canRead()

if (requireExternalSigning) {
    if (missingSigningFields.isNotEmpty()) {
        throw GradleException(
            "External signing is required, but missing signing properties: ${missingSigningFields.joinToString(", ")}."
        )
    }
    if (!storeFileValid) {
        throw GradleException(
            "External signing is required, but the configured keystore file does not exist or is not readable."
        )
    }
}

val externalSigningConfigured = missingSigningFields.isEmpty() && storeFileValid

android {
    namespace = "org.wulingcluster.hub"
    compileSdk = 34
    ndkVersion = configuredNdkVersion

    defaultConfig {
        applicationId = "org.wulingcluster.hub"
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        ndk {
            abiFilters += if (providers.gradleProperty("emulatorAbi").isPresent) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        if (externalSigningConfigured) {
            create("externalShared") {
                storeFile = resolvedStoreFile
                storePassword = storePasswordEntry!!.first
                keyAlias = keyAliasEntry!!.first
                keyPassword = keyPasswordEntry!!.first
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = if (externalSigningConfigured) {
                signingConfigs.getByName("externalShared")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        getByName("debug") {
            if (externalSigningConfigured && signDebugWithLauncher) {
                signingConfig = signingConfigs.getByName("externalShared")
            }
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            isDebuggable = false
            isMinifyEnabled = true
            // Installable on the same bench as debug. Never use this key for distribution.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "benchmark-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        aidl = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
    implementation(project(":cluster-sdk"))
    implementation(project(":core-protocol"))
    implementation(project(":core-theme"))
    implementation(project(":core-renderer"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
