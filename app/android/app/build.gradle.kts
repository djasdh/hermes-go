import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("dev.flutter.flutter-gradle-plugin")
}

val repoRoot = rootProject.projectDir.resolve("../..")
val preparePython = System.getenv("HERMES_PYTHON")?.takeIf { it.isNotBlank() }
    ?: if (System.getProperty("os.name").lowercase().contains("win")) "python" else "python3"

// ARM64 APK 内嵌 headless runtime：先由当前 bridge/src 生成 bridge.cjs，再确认/生成
// runtime archive 与 manifest。脚本在产物已与当前输入一致时快速跳过，因此本地手工
// `flutter build apk --flavor arm64` 仍然可用；过期或缺失时不会被静默复用。
val prepareHeadlessRuntime = tasks.register<Exec>("prepareHeadlessRuntime") {
    group = "hermes"
    description = "Build bridge/dist/bridge.cjs and synchronize the arm64 headless runtime"
    workingDir = repoRoot
    commandLine(preparePython, "tooling/prepare_runtime.py", "--abi", "arm64-v8a")
    outputs.upToDateWhen { false }
    doFirst { logger.lifecycle("Hermes Go: preparing headless runtime (bridge/src -> runtime/out)") }
}

// 手机插件随 APK 更新，已解压的 Ubuntu 也能使用新工具。仅打包运行所需源码。
val phonePlugin = tasks.register<Zip>("packageHermesPhonePlugin") {
    archiveFileName.set("hermes-phone.zip")
    destinationDirectory.set(layout.buildDirectory.dir("generated/hermesPhoneAssets"))
    from("../../../runtime/hermes/guest/phone_bootstrap.py") { rename { "__main__.py" } }
    from("../../../tools/hermes_plugin") {
        into("hermes-phone")
        include("*.py", "plugin.yaml")
    }
    from("../../../tools/hermes_mcp") {
        into("hermes_mcp")
        include("*.py")
        exclude("synthetic.py", "__main__.py", "server.py")
    }
}

abstract class GeneratePhoneCatalog : Exec() {
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
}
val generatePhoneCatalog = tasks.register<GeneratePhoneCatalog>("generatePhoneCatalog") {
    workingDir = repoRoot
    outputDirectory.set(layout.buildDirectory.dir("generated/phoneCatalog"))
    inputs.file(repoRoot.resolve("tooling/phone_catalog.py"))
    inputs.files(fileTree(repoRoot.resolve("tools/hermes_mcp")) { include("*.py") })
    commandLine(preparePython, "-B", "tooling/phone_catalog.py", outputDirectory.file("PhoneGroupSchemas.kt").get().asFile)
}

androidComponents {
    onVariants { variant ->
        variant.sources.java?.addGeneratedSourceDirectory(generatePhoneCatalog) { it.outputDirectory }
    }
    onVariants(selector().withFlavor("abi" to "arm64")) { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(phonePlugin) { it.destinationDirectory }
        // Zip 的输出是归档文件，AGP 无法从其父目录推导生产任务。
        val mergeAssets = "merge${variant.name.replaceFirstChar { it.uppercaseChar() }}Assets"
        tasks.matching { it.name == mergeAssets }.configureEach {
            dependsOn(phonePlugin, prepareHeadlessRuntime)
        }
    }
}

val keyProps = Properties().apply {
    rootProject.file("key.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

// Debug builds use the release key only when it is all there; they are never the build
// that should stop over a half-filled key.properties.
// A password may be nothing but spaces; a path or an alias may not.
val hasWholeReleaseKey = listOf("storeFile", "keyAlias").all { !keyProps.getProperty(it).isNullOrBlank() } &&
    listOf("storePassword", "keyPassword").all { !keyProps.getProperty(it).isNullOrEmpty() } &&
    file(keyProps.getProperty("storeFile")).exists()

// versionCode is the build minute, same encoding as tooling/build_number.py:
// (year - 2026) * 10^8 + MMDDhhmm at UTC+8. tooling/build-apk.sh passes it as
// --build-number; this covers builds that skip the script (flutter run, the
// IDE), where pubspec's `+1` placeholder would be a downgrade and make
// `flutter run` uninstall the installed app, data included.
fun buildMinuteVersionCode(): Int {
    val t = OffsetDateTime.now(ZoneOffset.ofHours(8))
    return (t.year - 2026) * 100_000_000 + t.monthValue * 1_000_000 + t.dayOfMonth * 10_000 + t.hour * 100 + t.minute
}

android {
    namespace = "io.github.djasdh.hermes_go"
    compileSdk = flutter.compileSdkVersion
    // The device tests under src/androidTest are AndroidTestCase tests; these platform libraries
    // carry that API (no longer in android.jar). Device-test classpath only.
    useLibrary("android.test.base")
    useLibrary("android.test.runner")
    ndkVersion = flutter.ndkVersion
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "io.github.djasdh.hermes_go"
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"
        minSdk = 26
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode.takeIf { it > 1 } ?: buildMinuteVersionCode()
        versionName = flutter.versionName
    }

    flavorDimensions += "abi"
    productFlavors {
        create("arm64") {
            dimension = "abi"
            ndk { abiFilters += "arm64-v8a" }
        }
        create("x64") {
            dimension = "abi"
            ndk { abiFilters += "x86_64" }
        }
    }

    sourceSets {
        getByName("main").assets.srcDir(repoRoot.resolve("third_party/sqlite-vec/notices"))
        getByName("arm64") {
            // Produced by runtime/hermes/build_runtime.py; missing until the runtime is built.
            assets.srcDir("../../../runtime/out/arm64-v8a/assets")
            jniLibs.srcDir("../../../runtime/out/arm64-v8a/jniLibs")
        }
    }

    packaging {
        // PRoot is executed from applicationInfo.nativeLibraryDir; keep the libs extracted.
        jniLibs.useLegacyPackaging = true
    }

    signingConfigs {
        if (hasWholeReleaseKey) {
            create("release") {
                storeFile = keyProps.getProperty("storeFile")?.let { file(it) }
                storePassword = keyProps.getProperty("storePassword")
                keyAlias = keyProps.getProperty("keyAlias")
                keyPassword = keyProps.getProperty("keyPassword")
                // All three schemes: AGP drops v1 for minSdk 24+, but some installers and
                // security scanners on Chinese ROMs still read the JAR signature.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // tooling/dev-run.sh installs debug over the release build on a phone, data
            // kept: Android only allows that with the same key.
            if (hasWholeReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
        release {
            // Use the release key when configured; local builds without key.properties fall back to debug.
            signingConfig = signingConfigs.getByName(if (hasWholeReleaseKey) "release" else "debug")
            proguardFiles("proguard-rules.pro")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    // Apache-2.0：为 M03 提供可加载 sqlite-vec 的独立 SQLite 驱动。
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
    implementation("androidx.core:core:1.17.0") // Apache-2.0，Android 16 实时活动通知
    // Bundled Chinese OCR. SDK statistics disclosed separately; initialization is opt-in per use.
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // 离线多模态向量与表情包识别（M01/M02）：LiteRT-LM 官方 Android 运行时，Apache-2.0。
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // Local Hermes runtime archive: XZ rootfs + POSIX tar extraction.
    implementation("org.tukaani:xz:1.10")                       // public domain
    implementation("org.apache.commons:commons-compress:1.27.1") // Apache-2.0
    implementation("commons-io:commons-io:2.16.1")               // Apache-2.0 (commons-compress)
    implementation("org.apache.commons:commons-lang3:3.17.0")    // Apache-2.0 (commons-compress)
    testImplementation("junit:junit:4.13.2")
    // Android stubs do not implement JSONObject in local JVM upgrade tests.
    testImplementation("org.json:json:20240303")
    // 不打扰模式 (phone/background): a shell-uid privileged display via Shizuku or self-ADB.
    implementation("dev.rikka.shizuku:api:13.1.5")       // MIT
    implementation("dev.rikka.shizuku:provider:13.1.5")  // MIT
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1") // used under its Apache-2.0 option; pulls in spake2-android (LGPL-3.0)
    implementation("org.conscrypt:conscrypt-android:2.8.0")         // Apache-2.0: libadb TLS/pairing
    // MIT: self-signed adb client cert. The same jdk15to18 family libadb-android
    // pulls in (bcprov-jdk15to18:1.81); adding jdk18on next to it duplicates every class.
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
}

// Test classes share no files or ports, and each fork is its own JVM. Half the cores:
// a fork per core starved the timing-sensitive concurrency tests on a 4-core runner.
tasks.withType<Test>().configureEach {
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
}
