pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "WulingClusterHub"
include(":cluster-sdk")
include(":core-protocol")
include(":core-theme")
include(":core-renderer")
include(":app")
include(":demo-client")
include(":demo-static-card")
