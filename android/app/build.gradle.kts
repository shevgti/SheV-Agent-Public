import java.io.File
import IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val configuredVersionCode = providers.gradleProperty("SHEV_VERSION_CODE")
    .map { it.toInt() }
    .getOrElse(55)
require(configuredVersionCode > 0) {
    "SHEV_VERSION_CODE must be a positive Android versionCode."
}

// The ARM64 inference engine is part of the APK. Only the multi-gigabyte GGUF
// weights are downloaded by the user after installation.
val bonsaiRuntimeJniDir = layout.buildDirectory.dir("generated/bonsaiRuntimeJni")
val prepareBonsaiRuntime = tasks.register("prepareBonsaiRuntime") {
    val outputDirectory = bonsaiRuntimeJniDir.get().asFile
    outputs.dir(outputDirectory)
    doLast {
        val runtimeTag = "bonsai-android-arm64-opencl"
        val archiveName = "bonsai-llama-android-arm64.zip"
        val archive = layout.buildDirectory.file("downloads/$archiveName").get().asFile
        archive.parentFile.mkdirs()
        fun downloadReleaseAsset(url: String, destination: File, timeoutMs: Int) {
            var lastFailure: java.io.IOException? = null
            repeat(3) { attempt ->
                destination.delete()
                val cacheBustedUrl = "$url?download=1&cacheBust=${System.nanoTime()}-$attempt"
                val connection = (URI(cacheBustedUrl).toURL().openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty("User-Agent", "MegaAgent-Android-Build")
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("Cache-Control", "no-cache, no-store")
                    setRequestProperty("Pragma", "no-cache")
                }
                try {
                    val status = connection.responseCode
                    if (status in 200..299) {
                        connection.inputStream.use { input ->
                            destination.outputStream().buffered().use { output -> input.copyTo(output) }
                        }
                        check(destination.isFile && destination.length() > 0L) {
                            "GitHub release asset download returned an empty file."
                        }
                        return
                    }
                    if (status == 618 || status in 500..599) {
                        lastFailure = java.io.IOException("Transient GitHub release asset HTTP $status for $url")
                        return@repeat
                    }
                    error("GitHub release asset request failed with HTTP $status for $url")
                } catch (failure: java.io.IOException) {
                    lastFailure = failure
                    if (attempt == 2) throw failure
                } finally {
                    connection.disconnect()
                }
            }
            destination.delete()
            throw lastFailure ?: java.io.IOException("GitHub release asset download failed after three attempts: $url")
        }

        val archiveUrl = "https://github.com/shevgti/SheV-Agent-Public/releases/download/$runtimeTag/$archiveName"
        if (!archive.isFile) downloadReleaseAsset(archiveUrl, archive, 120_000)

        val checksumFile = File(archive.parentFile, "$archiveName.sha256")
        downloadReleaseAsset("$archiveUrl.sha256", checksumFile, 30_000)
        val expectedSha256 = checksumFile.readText()
            .trim().split(Regex("\\s+")).first()
        check(expectedSha256.matches(Regex("[0-9a-fA-F]{64}"))) {
            "Pinned OpenCL runtime checksum asset is invalid."
        }
        val digest = MessageDigest.getInstance("SHA-256")
        archive.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        var actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (actualSha256 != expectedSha256) {
            archive.delete()
            downloadReleaseAsset(archiveUrl, archive, 120_000)
            val retryDigest = MessageDigest.getInstance("SHA-256")
            archive.inputStream().buffered().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    retryDigest.update(buffer, 0, count)
                }
            }
            actualSha256 = retryDigest.digest().joinToString("") { "%02x".format(it) }
        }
        check(actualSha256 == expectedSha256) {
            "Bonsai OpenCL ARM64 runtime checksum mismatch after retry: $actualSha256"
        }
        outputDirectory.deleteRecursively()
        val arm64Directory = outputDirectory.resolve("arm64-v8a")
        check(arm64Directory.mkdirs()) { "Cannot create generated ARM64 JNI directory." }
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val relative = entry.name.replace('\\', '/')
                require(!relative.startsWith("/") && relative.split('/').none { it == ".." }) {
                    "Bonsai runtime archive contains an unsafe path."
                }
                if (!entry.isDirectory && relative.startsWith("lib/") && relative.endsWith(".so")) {
                    val destination = arm64Directory.resolve(relative.substringAfterLast('/'))
                    destination.outputStream().buffered().use { output -> zip.copyTo(output) }
                }
                zip.closeEntry()
            }
        }
        listOf(
            "libc++_shared.so",
            "libOpenCL.so",
            "libggml-opencl.so",
            "libggml-base.so",
            "libggml-cpu.so",
            "libggml.so",
            "libllama.so",
            "libbonsai_jni.so"
        ).forEach { name ->
            check(arm64Directory.resolve(name).isFile) { "Bonsai runtime archive is missing $name." }
        }
    }
}

android {
    namespace = "com.shev.agent"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.shev.agent"
        minSdk = 28
        targetSdk = 35
        versionCode = configuredVersionCode
        versionName = "MegaAgent 0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val githubClientId = providers.gradleProperty("GITHUB_CLIENT_ID")
            .orElse(providers.environmentVariable("GITHUB_CLIENT_ID"))
            .getOrElse("")
        require(githubClientId.isEmpty() || githubClientId.matches(Regex("[A-Za-z0-9._-]{8,100}"))) {
            "GITHUB_CLIENT_ID must be a valid GitHub OAuth App / GitHub App client ID."
        }
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"$githubClientId\"")
    }
    signingConfigs {
        create("release") {
            val storePath = System.getenv("SHEV_UPLOAD_STORE_FILE")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("SHEV_UPLOAD_STORE_PASSWORD")
                keyAlias = System.getenv("SHEV_UPLOAD_KEY_ALIAS")
                keyPassword = System.getenv("SHEV_UPLOAD_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        jniLibs {
            // The bundled Codex App Server is an executable ELF placed in nativeLibraryDir.
            useLegacyPackaging = true
        }
        resources {
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/DEPENDENCIES"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

android.sourceSets.getByName("main").jniLibs.directories.add(bonsaiRuntimeJniDir.get().asFile.absolutePath)
tasks.named("preBuild").configure { dependsOn(prepareBonsaiRuntime) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    implementation("com.google.code.gson:gson:2.11.0")

    // Agentic WebView: semantic DOM snapshots, stable element refs and verified browser actions for Bonsai.
    implementation("dev.shantoislam.agenticwebview:browser-webview:0.3.1")
    implementation("dev.shantoislam.agenticwebview:agent-tools:0.3.1")

    // Optional offline Russian neural TTS runtime; model weights are downloaded on demand.
    implementation("com.k2fsa:sherpa-onnx:v2.0.1@aar")
    implementation("com.github.csukuangfj.piper-phonemize:piper-phonemize:v1.5.9")
    implementation("org.apache.commons:commons-compress:1.27.1")

    // Google ADK Kotlin + on-device LiteRT-LM inference.
    implementation("com.google.adk:google-adk-kotlin-core:1.5.0")
    implementation("com.google.adk:google-adk-kotlin-litertlm:1.5.0")
    ksp("com.google.adk:google-adk-kotlin-processor:1.5.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.16.1")
    ksp("androidx.room:room-compiler:2.8.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.15.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
