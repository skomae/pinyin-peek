import com.android.build.api.artifact.SingleArtifact
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.kapt")
}

android {
    namespace = "com.pinyinpeek"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.pinyinpeek"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1"
    }

    buildTypes {
        debug {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            ndk { abiFilters += listOf("arm64-v8a") }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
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
    }

    testOptions {
        // The sentence splitter is field arithmetic on RectF, asserted on the JVM:
        // the stub RectF's fields are real, its methods are not, and the splitter
        // never calls one.
        unitTests.isReturnDefaultValues = true
    }

    // Text reading models for the NPU (scripts/npu-models/make.sh). Gitignored: without
    // them the app builds the same and reads with ML Kit.
    sourceSets["main"].assets.srcDir(rootProject.file("models/npu"))
    androidResources { noCompress += listOf("onnx", "ppocr/weights.bin") }

    packaging.jniLibs {
        // The NPU opens its half of Qualcomm's library as a file, so it has to be unpacked.
        useLegacyPackaging = true
        // Only the NPU generation NpuGate lets through, and none of the other backends.
        excludes += listOf("V68", "V69", "V73", "V75", "V79").flatMap { listOf("**/libQnnHtp${it}Skel.so", "**/libQnnHtp${it}Stub.so") }
        excludes += listOf("**/libQnnGpu*.so", "**/libQnnCpu.so", "**/libQnnDsp*.so")
    }
}

dependencies {
    // Compose
    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    // CameraX
    implementation("androidx.camera:camera-core:1.5.0-alpha06")
    implementation("androidx.camera:camera-camera2:1.5.0-alpha06")
    implementation("androidx.camera:camera-lifecycle:1.5.0-alpha06")
    implementation("androidx.camera:camera-view:1.5.0-alpha06")

    // ML Kit: text recognition (Chinese) + translation + language id
    // Same as VoicePad: com.google.mlkit:translate:17.0.3 + language-id:17.0.6
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:translate:17.0.3")
    // Reading text on a Snapdragon's NPU (ocr/NpuOcr.kt)
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.29.0")
    implementation("com.google.mlkit:language-id:17.0.6")

    // Room for dictionary storage
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    kapt("androidx.room:room-compiler:2.7.1")

    // Background model download and retry
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // Core
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // HanLP (portable): Chinese word segmentation + pinyin, fully offline.
    // Bundles its core dictionary + pinyin data in the jar; no model download.
    implementation("com.hankcs:hanlp:portable-1.8.4")

    testImplementation("junit:junit:4.13.2")
}

/** Wall clock at configuration time; the APK guard only inspects APKs written after this. */
val invocationStartedAtMillis = System.currentTimeMillis()

/**
 * ML Kit's translation pack is a local artifact, not a tracked file: ~43 MB of already
 * compressed model data in `models/mlkit-translate/en_zh/` (gitignored — see "The
 * translation pack on your machine" in the README). When it is there it is packaged as
 * `assets/mlkit-models/en_zh/`; when it is absent this task produces an empty assets tree
 * and the build is a normal build.
 *
 * `com.google.mlkit:translate` has no bundled-model mode — it only knows
 * `TranslateRemoteModel` and reads its models from
 * `no_backup/com.google.mlkit.translate.models/<pair>/` — so the asset is a copy we put
 * where ML Kit reads it at runtime, not a location the library knows about.
 *
 * The copy is a *declared* generated asset source rather than a hand-run copy into
 * `src/main/assets`, so AGP merges it after it is written. (A copy racing an incremental
 * asset merge is how an APK once shipped with zero pack entries: merger.xml recorded the
 * pack as removed and the 100 MB APK had none of it.)
 */
abstract class PackageTranslatePackTask : DefaultTask() {

    /** The pack directory. Internal: its contents are declared through [packFiles]. */
    @get:Internal
    abstract val packRoot: DirectoryProperty

    /** The pack's files, empty when this machine has no pack. Missing is normal: CI won't. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val packFiles: ConfigurableFileCollection

    /** Assets root for the variant: the pack lands at `mlkit-models/en_zh/` under it. */
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun packagePack() {
        val assetsRoot = outputDirectory.get().asFile
        assetsRoot.deleteRecursively()
        val target = File(assetsRoot, "mlkit-models/en_zh")
        val root = packRoot.get().asFile
        val files = packFiles.files
        if (files.isEmpty()) {
            // Nothing to package. The app falls back to ML Kit's download, then to glosses.
            logger.lifecycle("translate pack: ${root.path} has no files here; building without it")
            return
        }
        var bytes = 0L
        files.forEach { file ->
            val out = File(target, file.relativeTo(root).invariantSeparatorsPath)
            out.parentFile?.mkdirs()
            file.copyTo(out, overwrite = true)
            bytes += file.length()
        }
        logger.lifecycle("translate pack: packaged ${files.size} files ($bytes bytes) from ${root.path}")
    }
}

/**
 * Asserts the APK actually carries the pack it was supposed to. Runs only when the source
 * pack exists, so a build without it (CI, a fresh clone) is untouched.
 *
 * Bound per variant to that variant's own APK output directory, finalized by both
 * `package*` and `assemble*` — any invocation that writes an APK is checked — and it
 * ignores APKs older than this invocation, so a stale release APK cannot fail an
 * `assembleDebug`.
 */
abstract class VerifyTranslatePackTask : DefaultTask() {

    @get:Internal abstract val apkDirectory: DirectoryProperty
    @get:Internal abstract val packDirectory: DirectoryProperty
    @get:Internal abstract val invocationStartedAt: Property<Long>

    @TaskAction
    fun verify() {
        val source = packDirectory.orNull?.asFile?.takeIf { it.isDirectory }
        if (source == null) {
            logger.lifecycle("verifyTranslatePack: no pack on this machine, nothing to verify")
            return
        }
        val prefix = "assets/mlkit-models/en_zh/"
        val expected = source.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(source).invariantSeparatorsPath }
            .toSet()
        check(expected.isNotEmpty()) { "translation pack source is empty: $source" }

        val startedAt = invocationStartedAt.get()
        val apks = apkDirectory.get().asFile.listFiles()
            .orEmpty()
            .filter { it.isFile && it.extension == "apk" && it.lastModified() >= startedAt }
            .sortedBy { it.name }
        if (apks.isEmpty()) {
            logger.lifecycle("verifyTranslatePack: this build wrote no APK, nothing to verify")
            return
        }
        apks.forEach { apk ->
            ZipFile(apk).use { zip ->
                val packed = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.startsWith(prefix) }
                    .map { it.name.removePrefix(prefix) }
                    .toSet()
                val missing = expected - packed
                check(missing.isEmpty()) {
                    "${apk.name} is missing ${missing.size} pack files (${missing.take(3).joinToString()}) — " +
                        "the asset merge dropped the translation pack."
                }
            }
            logger.lifecycle("verifyTranslatePack: ${apk.name} carries all ${expected.size} pack files")
        }
    }
}

androidComponents {
    onVariants { variant ->
        val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
        // The pack lives at the repo root, next to the module, and is gitignored.
        val packDir = rootProject.layout.projectDirectory.dir("models/mlkit-translate/en_zh")
        val packagePack = tasks.register<PackageTranslatePackTask>("packageTranslatePack$suffix") {
            packRoot.set(packDir)
            // A file tree, so a missing pack is an empty input rather than a missing one.
            packFiles.from(fileTree(packDir))
            outputDirectory.set(layout.buildDirectory.dir("generated/translatePack/$suffix"))
        }
        // AGP: this variant's assets include whatever that task produces, so the merge
        // waits for it instead of racing it.
        variant.sources.assets?.addGeneratedSourceDirectory(packagePack, PackageTranslatePackTask::outputDirectory)

        val verify = tasks.register<VerifyTranslatePackTask>("verifyTranslatePack$suffix") {
            apkDirectory.set(variant.artifacts.get(SingleArtifact.APK))
            packDirectory.set(packDir)
            invocationStartedAt.set(invocationStartedAtMillis)
            outputs.upToDateWhen { false }
        }
        tasks.matching { it.name == "package$suffix" || it.name == "assemble$suffix" }
            .configureEach { finalizedBy(verify) }
    }
}