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
        versionCode = 2
        versionName = "0.1.1"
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
    from("../../backend/.runtime/zipformer") { include("*.onnx", "tokens.txt"); into("asr") }
    from("../../backend/.runtime/melo") { include("model.int8.onnx", "*.txt", "*.fst", "LICENSE"); into("tts") }
    from("../../backend/.runtime/voice-en") { include("vits-ljs.int8.onnx", "lexicon.txt", "tokens.txt", "README.md"); into("tts-en") }
    doFirst {
        require(listOf("vits-ljs.int8.onnx", "lexicon.txt", "tokens.txt").all { file("../../backend/.runtime/voice-en/$it").isFile }) { "Install the English voice with fetch-speech.sh" }
        require(listOf("model.int8.onnx", "tokens.txt", "lexicon.txt", "phone.fst", "number.fst", "date.fst", "new_heteronym.fst", "LICENSE").all { file("../../backend/.runtime/melo/$it").isFile }) { "Install the bilingual speech assets with fetch-speech.sh" }
        require(file("../../frontend/dist/index.html").isFile) { "Build frontend first" }
        require(file("../../backend/.runtime/zipformer").listFiles { f -> f.extension == "onnx" }?.size == 3) { "Install the Zipformer models first" }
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
