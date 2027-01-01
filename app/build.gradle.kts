import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// 本机正式签名配置：keystore.properties 放在仓库根（.gitignore 已排除，不入库）；
// 也可以改用 Gradle 用户目录 gradle.properties 里的 HANBAO_* 属性。
val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

// ---- 原生库裁剪口径（build-config.toml 的 [build.native] 与 build.sh 的 --no-llm / --no-onnx） ----
// build-config.toml 中 [build.native] 的 include_llm / include_onnx 默认都为 true，
// 供端侧模型部署时按包挑选 so；任一处设为 false 就剔除对应原生库。
// -PexcludeLlm=true 不带本机大模型（libhanbao_llm.so 与 llama.cpp 系列 .so）；
// -PexcludeOnnx=true 不带 onnx 语音（sherpa-onnx / onnxruntime 的 .so），且同时排除 llm。
// 只从 APK 打包里剔除原生库，代码照编，运行时由 NativeFeatures 探测后隐藏卡片并降级。
fun nativeIncluded(key: String): Boolean {
    val text = rootProject.file("build-config.toml").readText()
    val section = text.substringAfter("[build.native]", "")
    val line = section.lineSequence().firstOrNull { it.trim().startsWith("$key =") } ?: return true
    return line.substringAfter("=", "").substringBefore("#").trim()
        .toBooleanStrictOrNull() ?: true
}
val configExcludeOnnx = !nativeIncluded("include_onnx")
val configExcludeLlm = !nativeIncluded("include_llm")
val excludeOnnx = configExcludeOnnx || (project.findProperty("excludeOnnx") as String?).toBoolean()
val excludeLlm = configExcludeLlm || excludeOnnx || (project.findProperty("excludeLlm") as String?).toBoolean()

android {
    namespace = "com.rabbitc.hanbao"
    compileSdk = 35
    // 本机已安装的 NDK；AGP 8.x 要求显式声明，否则配置期就报 NDK not configured。
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.rabbitc.hanbao"
        minSdk = 26
        targetSdk = 35
        // 数字版本号只增不减（单调不减），与产品版本号字符串解耦，保证侧载覆盖安装始终识别为升级。
        versionCode = 106
        // 三段式产品版本，与 GitHub 发行 tag vX.Y.Z 一致。
        versionName = "1.0.0"

        // Lua 插件引擎：由 android-lua/（Rust + mlua）交叉编译成 .so，
        // 放在 src/main/jniLibs/<abi>/，Java 侧 LuaState.java 接口不变。
        // 只编 64 位，避免 32 位 ABI 上指针/jlong 转换多一套验证面。
        // 发布与本地安装包只装 arm64-v8a：同时塞入 x86_64 会让 so 体积多出约 40 MB。
        // CI 用 -PincludeX86=true 单独验证 x86_64 仍能正常打包，源码与 jniLibs 仍保留两套 ABI。
        val includeX86 = (project.findProperty("includeX86") as String?).toBoolean()
        ndk {
            abiFilters += if (includeX86) {
                listOf("arm64-v8a", "x86_64")
            } else {
                listOf("arm64-v8a")
            }
        }
    }

    // 原生库裁剪口径见文件顶部 excludeLlm / excludeOnnx；patterns 不要重复定义。
    packaging {
        jniLibs {
            // 原生库解压到 nativeLibraryDir：llama.cpp 开了 GGML_BACKEND_DL，要扫描目录里的
            // libggml-cpu-* 变体并按 CPU 打分选最优；包内不落盘时会一个后端都加载不到。
            useLegacyPackaging = true
            if (excludeLlm) {
                excludes += listOf(
                    "**/libhanbao_llm.so",
                    "**/libllama.so",
                    "**/libllama-common.so",
                    "**/libggml*.so",
                    "**/libomp.so",
                )
            }
            if (excludeOnnx) {
                excludes += listOf(
                    "**/libonnxruntime.so",
                    "**/libsherpa-onnx-*.so",
                )
            }
        }
    }

    signingConfigs {
        // 正式签名：keystore 放 keystore/hanbao-release.jks（.gitignore 已排除，不入库），
        // 密码写在 ~/.gradle/gradle.properties（不进仓库）里由下面读取：
        // HANBAO_STORE_PASSWORD / HANBAO_KEY_PASSWORD，可选 HANBAO_STORE_FILE、HANBAO_KEY_ALIAS。
        create("official") {
            val storeFilePath = keystoreProps.getProperty("storeFile")
                ?: (project.findProperty("HANBAO_STORE_FILE") as String?)
                ?: "keystore/hanbao-release.jks"
            val store = rootProject.file(storeFilePath)
            if (store.exists()) {
                storeFile = store
                storePassword = keystoreProps.getProperty("storePassword")
                    ?: (project.findProperty("HANBAO_STORE_PASSWORD") as String?)
                keyAlias = keystoreProps.getProperty("keyAlias")
                    ?: (project.findProperty("HANBAO_KEY_ALIAS") as String?)
                    ?: "hanbao"
                keyPassword = keystoreProps.getProperty("keyPassword")
                    ?: (project.findProperty("HANBAO_KEY_PASSWORD") as String?)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // release 只用正式签名；缺 keystore 或密码时让 release 签名失败，
            // 不再静默回落到 Android Debug 证书，避免正式包带 debug 签名主体。
            signingConfig = signingConfigs.getByName("official")
        }
    }

    androidResources {
        // 嵌入权重动辄几百 MB，且本身就是压缩格式；不让 aapt 再压一遍，
        // 既省打包时间，也让运行时 AssetManager 直接 mmap 释放，避免大文件解压占内存。
        noCompress += listOf("gguf", "onnx", "bin")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        // 仅用于判断 BuildConfig.DEBUG：调试面板（如主动消息 30 秒测试）只在 debug 包出现
        buildConfig = true
    }

    // v3 种子库只在 debug 包打包进 assets，供真机验证种子库换入流程；release 包里不存在这个文件，也没有入口。
    sourceSets.getByName("debug") {
        assets.srcDirs("src/testFixtures/assets")
    }

    // 本地 JVM 单测走 classpath 回退读取模板：把生成的 assets/prompts 挂进 test 资源根。
    // APK 运行时则走 AssetManager（CompanionApp 启动时注入 PromptTemplates）。
    sourceSets.getByName("test") {
        resources.srcDir("src/main/assets/prompts")
    }

}

// packaging 的 jniLibs 排除项不会自动进任务输入：连续打不同裁剪口径时，
// merge/strip/package 任务会误判 UP-TO-DATE 复用上一个口径的原生库，这里显式声明。
tasks.configureEach {
    if (name.contains("NativeLibs") || name.startsWith("package")) {
        inputs.property("jniExcludeLlm", excludeLlm)
        inputs.property("jniExcludeOnnx", excludeOnnx)
    }
}

// ---- 提示词模板同步 ----
// 提示词唯一真相源在仓库根 prompt/；这里在构建与单测前同步到 assets/prompts/，
// 避免两端手改副本造成漂移。Sync 任务会镜像删除源目录里已移除的旧模板。
val syncPrompts by tasks.registering(Sync::class) {
    from(rootProject.file("prompt")) {
        include("*.tmpl")
    }
    into(layout.projectDirectory.dir("src/main/assets/prompts"))
}

// ---- 构建期嵌入模型 ----
// 真相源在根目录 build-config.toml；默认关闭时脚本只清理旧产物，开启后把声明的
// 本机大模型 / ASR / TTS 文件拷到 assets/embedded_models/ 并生成 manifest.json。
// 权重目录已被 .gitignore 排除，避免几百 MB 的二进制进 Git。
val syncEmbeddedModels by tasks.registering(Exec::class) {
    workingDir = rootProject.projectDir
    commandLine("python", "tools/build_embedded_models.py")
    inputs.file(rootProject.file("build-config.toml"))
    inputs.file(rootProject.file("tools/build_embedded_models.py"))
    outputs.dir(layout.projectDirectory.dir("src/main/assets/embedded_models"))
}

// AGP 的 preBuild 是所有变体的前置任务；单元测试还有各自的前置构建任务，一并挂上。
tasks.matching { it.name == "preBuild" || it.name.endsWith("UnitTestBuild") }.configureEach {
    dependsOn(syncPrompts, syncEmbeddedModels)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")

    // 本地离线语音识别（SenseVoice，sherpa-onnx）：AAR 已剔除 32 位 ABI，只保留
    // arm64-v8a 与 x86_64，与项目两套 64 位原生库口径一致；239 MB 模型权重不打进
    // APK，由 AI 服务页按需下载到 filesDir/sensevoice/。
    implementation(files("libs/sherpa-onnx-2.0.4-arm64-x86_64.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.core:core-ktx:1.15.0")

    // Markdown 附件预览：原生 Spannable 渲染，覆盖标题/列表/表格/代码/LaTeX 公式。
    // ext-latex 内部用 jlatexmath-android 把 $$...$$ 和 $...$ 真正渲染成公式图，
    // 不自己写解析——文件文字识别只走服务商，本地仅做用户侧预览，UI 渲染用框架更稳。
    val markwon = "4.6.2"
    implementation("io.noties.markwon:core:$markwon")
    implementation("io.noties.markwon:ext-tables:$markwon")
    implementation("io.noties.markwon:inline-parser:$markwon")
    implementation("io.noties.markwon:ext-latex:$markwon")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
