pluginManagement {
    repositories {
        google()
        // Hosted runners can exhaust Maven Central's shared IP quota.
        if (System.getenv("GITHUB_ACTIONS") == "true")
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (System.getenv("GITHUB_ACTIONS") == "true")
            maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()
    }
}
rootProject.name = "PurplePrompt"
include(":app")

// The disposable-emulator helper is excluded from all normal builds.
if (providers.gradleProperty("talkUiProbe").isPresent) include(":probe")
