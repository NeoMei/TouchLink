import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ppocrRecModelPath = providers.gradleProperty("touchlink.ppocrRecModelPath")
    .orNull
    ?.trim()
    .orEmpty()
val enableLoginVerification = providers.gradleProperty("touchlink.loginVerification")
    .orNull == "true"
val enablePpOcrPilot = ppocrRecModelPath.isNotEmpty()
val expectedPpOcrSha256 = "48fc40f24f6d2a207a2b1091d3437eb3cc3eb6b676dc3ef9c37384005483683b"
val generatedOcrAssetsDir = layout.buildDirectory.dir("generated/ppocrSecondPass/assets")
val requestedAbiFilters = providers.gradleProperty("touchlink.abiFilters")
    .orNull
    ?.split(',')
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    .orEmpty()

// Only the opt-in, locally scoped test build contains the social runner or its target.
val socialTestDir = providers.gradleProperty("touchlink.socialTestDir").orNull?.let { file(it) }
if (socialTestDir != null) {
    require(socialTestDir.listFiles()?.singleOrNull()?.let {
        it.name == "social-test.json" && it.isFile && it.length() in 1..2048
    } == true) { "Use a separate directory containing only social-test.json" }
}

android {
    sourceSets.getByName("main") {
        java.srcDir(if (socialTestDir == null) "src/noSocialTest/java" else "src/socialTest/java")
        if (socialTestDir != null) assets.srcDir(socialTestDir)
    }
    if (socialTestDir != null) sourceSets.getByName("test").java.srcDir("src/socialCheck/java")
    namespace = "com.touchlink.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.touchlink.android"
        minSdk = 29
        targetSdk = 35
        versionCode = 87
        versionName = "0.6.73"
        buildConfigField("boolean", "LISTENER_READY",
            (enableLoginVerification && providers.gradleProperty("touchlink.listenerReady").orNull == "true").toString())
        buildConfigField("boolean", "OWNER_CONFIRMATION",
            (enableLoginVerification && providers.gradleProperty("touchlink.ownerConfirmation").orNull == "true").toString())
        buildConfigField("boolean", "LOGIN_VERIFICATION", enableLoginVerification.toString())
        buildConfigField("boolean", "PPOCR_ENABLED", enablePpOcrPilot.toString())
        buildConfigField("boolean", "SB_OWNER_EVENTS", (providers.gradleProperty("touchlink.ownerEvents").orNull == "true").toString())
        buildConfigField("boolean", "SB_DISPATCH", (providers.gradleProperty("touchlink.dispatch").orNull == "true").toString())
        buildConfigField("boolean", "CLONE_RECEPTION",
            (providers.gradleProperty("touchlink.cloneReception").orNull == "true").toString())
        buildConfigField("boolean", "XHS_RECEPTION",
            (providers.gradleProperty("touchlink.xhsReception").orNull == "true").toString())
        buildConfigField("boolean", "GROUP_RECEPTION",
            (providers.gradleProperty("touchlink.groupReception").orNull == "true").toString())
        if (requestedAbiFilters.isNotEmpty()) {
            ndk {
                abiFilters.addAll(requestedAbiFilters)
            }
        }
    }

    if (enablePpOcrPilot) {
        sourceSets {
            getByName("main") {
                java.srcDir("src/pilotOcr/java")
            }
        }
    }

    buildTypes {
        if (socialTestDir != null) configureEach { versionNameSuffix = "-social" }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

if (enablePpOcrPilot) {
    val preparePpOcrSecondPassAsset = tasks.register("preparePpOcrSecondPassAsset") {
        inputs.property("modelPath", ppocrRecModelPath)
        inputs.property("expectedSha256", expectedPpOcrSha256)
        outputs.dir(generatedOcrAssetsDir)
        doLast {
            val srcFile = file(ppocrRecModelPath)
            if (!srcFile.isFile) {
                throw GradleException("touchlink.ppocrRecModelPath does not exist or is not a file: $ppocrRecModelPath")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            srcFile.inputStream().use { input ->
                val buf = ByteArray(65_536)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualSha256 != expectedPpOcrSha256) {
                throw GradleException(
                    "PP-OCRv4 rec model SHA-256 mismatch: expected=$expectedPpOcrSha256 actual=$actualSha256"
                )
            }
            val outRoot = generatedOcrAssetsDir.get().asFile
            outRoot.deleteRecursively()
            val outFile = outRoot.resolve("ocr_second_pass/ppocrv4_rec_infer.onnx")
            outFile.parentFile.mkdirs()
            srcFile.copyTo(outFile, overwrite = true)
        }
    }
    android.sourceSets.getByName("main").assets.srcDir(
        files(generatedOcrAssetsDir).builtBy(preparePpOcrSecondPassAsset)
    )
    tasks.named("preBuild") {
        dependsOn(preparePpOcrSecondPassAsset)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    if (enablePpOcrPilot) {
        implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
