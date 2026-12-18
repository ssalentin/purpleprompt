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
rootProject.name = "PurplePrompt"
include(":app")

// The disposable-emulator helper is excluded from all normal builds.
if (providers.gradleProperty("talkUiProbe").isPresent) include(":probe")
