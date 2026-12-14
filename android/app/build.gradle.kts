plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "io.tingcue.lite"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.tingcue.lite"
        minSdk = 26
        targetSdk = 35
        versionCode = 19
        versionName = "0.1.18"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildTypes { getByName("debug") { applicationIdSuffix = ".debug" } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "onnx" }
    sourceSets["androidTest"].assets.srcDir(rootProject.file("qa"))
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/tingcueAssets"))
    packaging.resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/INDEX.LIST", "META-INF/LICENSE.md", "META-INF/NOTICE.md")
}
val bundleContent by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("generated/tingcueAssets"))
    from("../../frontend/dist") { into("web") }
    from("../../backend/.runtime/vad") { include("silero_vad.onnx", "LICENSE"); into("vad") }
    from("../../backend/.runtime/speaker") { include("campplus.onnx"); into("speaker") }
    doFirst {
        require(file("../../backend/.runtime/speaker/campplus.onnx").isFile) { "Install the speaker model with fetch-speech.sh" }
        require(file("../../backend/.runtime/vad/silero_vad.onnx").isFile) { "Install the voice detector with fetch-speech.sh" }
        require(file("../../frontend/dist/index.html").isFile) { "Build frontend first" }
    }
}
tasks.named("preBuild").configure { dependsOn(bundleContent) }
dependencies {
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.sqlite:sqlite-bundled:2.5.2")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
