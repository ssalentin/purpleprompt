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
        buildConfigField("boolean", "TEST_TONE", "false")
        versionCode = 16
        versionName = "0.10.0-rc.2"
        val gateway = providers.gradleProperty("talkServer").orNull.orEmpty().trimEnd('/')
        require(gateway.isEmpty() || Regex("https://[a-zA-Z0-9._:/-]+").matches(gateway))
        buildConfigField("String", "DEFAULT_SERVER", "\"$gateway\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        debug {
            // Optional instrumentation only in the emulator build. No call telemetry in shipped APKs.
            buildConfigField("boolean", "TEST_TONE", providers.gradleProperty("talkUiProbe").isPresent.toString())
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
    // Both dispatch paths run the same spoken-title examples. Test data stays out of the APK.
    sourceSets.getByName("test").resources.srcDir("../../server/test/fixtures")
    packaging.jniLibs.useLegacyPackaging = true
}
kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("org.commonmark:commonmark-ext-github:0.33.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

tasks.withType<Test>().configureEach {
    // Integration probes depend on real services. A cached JVM test report cannot certify a new call.
    val direct = providers.environmentVariable("TALK_DIRECT_TEST").orNull == "1"
    inputs.property("usesLocalT3", direct)
    val live = providers.environmentVariable("TALK_LIVE_TEST").orNull == "1"
    val video = providers.environmentVariable("TALK_DEMO").orNull == "1"
    inputs.property("usesLiveVoice", live)
    inputs.property("rendersDemo", video)
    outputs.upToDateWhen { !live && !video && !direct }
    outputs.doNotCacheIf("Explicit integration or media capture") { live || video || direct }
    maxHeapSize = "1536m"
    systemProperty("robolectric.dependency.repo.url", if (System.getenv("GITHUB_ACTIONS") == "true")
        "https://maven-central.storage-download.googleapis.com/maven2" else "https://repo.maven.apache.org/maven2")
}
