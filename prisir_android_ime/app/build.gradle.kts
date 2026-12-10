plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lingxi.ime"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lingxi.ime"
        minSdk = 24
        targetSdk = 34
        versionCode = 21
        versionName = "2.0.0-alpha.21-voice-glow-wide"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // 全量词库打进 assets（装完即用）；db 不压缩，首启拷贝更快
    androidResources {
        // db/midx 词库 + onnx 语音模型不压缩：装完即用、首启免解压复制
        noCompress += listOf("db", "midx", "onnx")
    }
    packaging { resources.excludes += setOf("META-INF/*") }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    // 手写识别：on-device ONNX Runtime（完全本地，与 Windows 的 prisir_hw.exe 同一套 ochw 模型）
    // 手写功能已下线（2026-11-19）：ONNX Runtime 不再需要，包体省一大截
    // implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
}

// ── 引擎 .so 自动构建（2026-12-06：修复 .so 与 Rust 源码漂移）────────────────
// 背景：libprisir_ime.so 一直是手工编译后拷进 jniLibs，构建里没有任何集成。
// 2026-12-06 排查发现安卓端的 .so 停在 11-26 05:49，比「整句作首选候选」进仓
// （同日 05:56）还早 7 分钟 —— 结果长输入只能出首音节单字，用户侧表现为
// "打多了没有候选，只能录短词"。
// 现在：assemble 前自动交叉编译，Rust 源码没变则跳过（Gradle up-to-date）。
// 没有 Rust 工具链的机器可加 -PskipEngineBuild=true 跳过。
val engineDir = rootProject.projectDir.parentFile.resolve("prisir_ime")
val jniArm64Dir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a")

tasks.register<Exec>("buildEngineSo") {
    group = "build"
    description = "交叉编译共享 Rust 引擎(arm64-v8a) 到 jniLibs"

    workingDir = engineDir
    inputs.dir(engineDir.resolve("src"))
    inputs.file(engineDir.resolve("Cargo.toml"))
    outputs.file(jniArm64Dir.file("libprisir_ime.so"))

    onlyIf { project.findProperty("skipEngineBuild")?.toString()?.toBoolean() != true }

    doFirst {
        val home = System.getProperty("user.home")
        val cargo = listOf(
            File(home, ".cargo/bin/cargo.exe"),
            File(home, ".cargo/bin/cargo"),
        ).firstOrNull { it.exists() }?.absolutePath ?: "cargo"

        // cargo-ndk 需要 NDK 路径；优先环境变量，否则取 SDK 下最新一个
        val sdk = System.getenv("ANDROID_SDK_ROOT")
            ?: System.getenv("ANDROID_HOME")
            ?: runCatching { android.sdkDirectory.absolutePath }.getOrNull()
        val ndk = System.getenv("ANDROID_NDK_HOME")
            ?: sdk?.let { s ->
                File(s, "ndk").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.lastOrNull()?.absolutePath
            }
        if (!ndk.isNullOrBlank()) environment("ANDROID_NDK_HOME", ndk)

        logger.lifecycle("[engine] cargo=$cargo ndk=${ndk ?: "(cargo-ndk 自行探测)"}")
        commandLine(
            cargo, "ndk", "-t", "arm64-v8a",
            "-o", jniArm64Dir.asFile.absolutePath,
            "build", "--release",
        )
    }
}

tasks.named("preBuild").configure { dependsOn("buildEngineSo") }
