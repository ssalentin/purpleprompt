plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.t3talk"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.t3talk"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1"
        val gateway = providers.gradleProperty("talkServer").orNull.orEmpty().trimEnd('/')
        require(gateway.isEmpty() || Regex("https://[a-zA-Z0-9._:/-]+").matches(gateway))
        buildConfigField("String", "DEFAULT_SERVER", "\"$gateway\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-dev"
        }
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    packaging.jniLibs.useLegacyPackaging = true
}
kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "1536m"
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
}
