import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
}

providers.environmentVariable("PIKPAK_APP_BUILD_DIR").orNull?.let {
    layout.buildDirectory.set(file(it))
}

val shrinkRelease = providers.gradleProperty("pikpakShrinkRelease").orElse("true").get().toBooleanStrict()
val tmdbReadToken = providers.environmentVariable("TMDB_API_READ_TOKEN").orNull.orEmpty().trim()
require(tmdbReadToken.isEmpty() || Regex("[A-Za-z0-9._~+/=-]{32,4096}").matches(tmdbReadToken)) {
    "TMDB_API_READ_TOKEN must contain a TMDB read access token without the Bearer prefix"
}

// CI can supply a pair for a single build. Local builds can reuse a private file outside the checkout.
fun danDanPlayCredentials(): Pair<String, String> {
    val appId = providers.environmentVariable("DANDANPLAY_APP_ID").orNull
    val secret = providers.environmentVariable("DANDANPLAY_APP_SECRET").orNull
    if (appId != null || secret != null) return appId.orEmpty().trim() to secret.orEmpty().trim()

    val file = gradle.gradleUserHomeDir.resolve("pikpak-droid/dandanplay.json")
    if (!file.isFile) return "" to ""
    val config = runCatching { JsonSlurper().parse(file) as Map<*, *> }
        .getOrElse { error("Invalid DanDanPlay configuration in $file") }
    return (config["appId"] as? String).orEmpty().trim() to (config["appSecret"] as? String).orEmpty().trim()
}

val metadataSource = rootProject.file("metadata-go")
val metadataOutput = layout.buildDirectory.dir("generated/metadata")
val metadataCache = providers.environmentVariable("PIKPAK_METADATA_GO_HOME")
    .orElse(gradle.gradleUserHomeDir.resolve("pikpak-metadata").absolutePath)
val buildMetaTube = tasks.register<Exec>("buildMetaTube") {
    inputs.dir(metadataSource)
    inputs.property("goToolchain", providers.environmentVariable("GOTOOLCHAIN").orElse("auto"))
    outputs.dir(metadataOutput.map { it.dir("jni") })
    outputs.dir(metadataOutput.map { it.dir("assets") })
    workingDir(metadataSource)
    commandLine("python3", "-B", "build.py", metadataOutput.get().asFile.absolutePath, metadataCache.get(),
        if (gradle.startParameter.isOffline) "offline" else "online")
}

android {
    sourceSets.getByName("main") {
        jniLibs.directories.add(metadataOutput.get().dir("jni").asFile.absolutePath)
        assets.directories.add(metadataOutput.get().dir("assets").asFile.absolutePath)
    }
    namespace = "com.snaix.pikpak"
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.snaix.pikpak"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 51
        versionName = "0.1.16"
        ndk.abiFilters += "arm64-v8a"
        val (appId, secret) = danDanPlayCredentials()
        require(appId.isEmpty() == secret.isEmpty()) { "Provide both DanDanPlay application credentials together" }
        resValue("string", "danmaku_app_id", appId)
        resValue("string", "danmaku_app_secret", secret)
        resValue("string", "tmdb_app_read_token", tmdbReadToken)
    }

    signingConfigs.getByName("debug") {
        providers.environmentVariable("PIKPAK_DROID_TEST_KEYSTORE").orNull?.let { storeFile = file(it) }
    }
    buildTypes.getByName("debug") {
        applicationIdSuffix = ".qa"
        versionNameSuffix = "-test"
    }
    buildTypes.getByName("release") {
        isMinifyEnabled = shrinkRelease
        isShrinkResources = shrinkRelease
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }

    buildFeatures.resValues = true
    androidResources {
        // Retain the app's supported languages and their dependency fallbacks.
        localeFilters += listOf(
            "en", "en-rUS", "en-rGB", "en-rAU", "en-rCA", "en-rIN", "en-rPH",
            "zh", "zh-rCN", "zh-rTW", "zh-rHK", "b+zh+Hans", "b+zh+Hant",
        )
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

tasks.named("preBuild") { dependsOn(buildMetaTube) }

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

// SESL artifacts replace Jetpack classes under the same AndroidX namespaces.
configurations.configureEach {
    listOf(
        "androidx.core" to "core", "androidx.core" to "core-ktx",
        "androidx.appcompat" to "appcompat",
        "androidx.fragment" to "fragment", "androidx.fragment" to "fragment-ktx",
        "androidx.customview" to "customview",
        "androidx.coordinatorlayout" to "coordinatorlayout",
        "androidx.drawerlayout" to "drawerlayout",
        "androidx.viewpager" to "viewpager", "androidx.viewpager2" to "viewpager2",
        "androidx.preference" to "preference", "androidx.recyclerview" to "recyclerview",
        "androidx.slidingpanelayout" to "slidingpanelayout",
        "androidx.swiperefreshlayout" to "swiperefreshlayout",
        "com.google.android.material" to "material",
    ).forEach { (group, module) -> exclude(group = group, module = module) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")

    implementation("io.github.tribalfs:oneui-design:0.9.20+oneui8") {
        // Optional picker modules share an Android namespace. This app uses the system picker.
        exclude(group = "sesl.androidx.picker", module = "picker-app")
        exclude(group = "sesl.androidx.picker", module = "picker-color")
        // CameraX and ML Kit are only used by One UI's QR scanner, which the app does not expose.
        exclude(group = "androidx.camera")
        exclude(group = "com.google.android.gms", module = "play-services-mlkit-barcode-scanning")
        exclude(group = "com.google.mlkit", module = "barcode-scanning-common")
    }
    implementation("io.github.oneuiproject:icons:1.1.0")
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("org.jsoup:jsoup:1.24.1")
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("androidx.media3:media3-ui:$media3")
}
