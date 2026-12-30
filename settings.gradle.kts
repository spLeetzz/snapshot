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
rootProject.name = "snapshot"
include(
    ":core-model",
    ":core-engine",
    ":core-ml",
    ":core-media",
    ":core-worker",
    ":app",
)
