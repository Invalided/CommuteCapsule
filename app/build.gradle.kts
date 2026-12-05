plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.busnotice.commute"
    compileSdk = 36

    defaultConfig {
        // 包名可通过环境变量 APP_ID 覆盖
        applicationId = System.getenv("APP_ID") ?: "io.github.commutecapsule"
        // 图标配色：存在可选扩展目录 src/extra 时使用备用配色（蓝底白车），否则使用默认配色（深底金车）
        val hasExtra = file("src/extra").exists()
        resValue("color", "launcher_bg", if (hasExtra) "#FF3D6BE0" else "#FF151C33")
        resValue("color", "launcher_fg", if (hasExtra) "#FFFFFFFF" else "#FFE8C27A")
        minSdk = 31
        targetSdk = 36
        // 版本号：CI 由 git 标签算出 VERSION_NAME（如 0.4.0、0.5.0-beta.2 或 0.4.1-dev.12）
        // versionCode = (主*10000+次*100+修订)*100+阶段号，保证测试版之间、测试版到正式版均递增：
        // alpha.N = N，beta.N = 20+N，rc.N = 60+N（N 取 1–19），正式版 = 99，开发版与本地构建 = 0
        val ver = System.getenv("VERSION_NAME") ?: "0.0.0-local"
        val (vMaj, vMin, vPat) = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(ver)!!.destructured
        val pre = ver.substringAfter('-', "")
        val stage = Regex("""^(alpha|beta|rc)\.(\d+)$""").find(pre)?.destructured?.let { (kind, n) ->
            require(n.toInt() in 1..19) { "预发布序号须在 1–19 之间：$ver" }
            mapOf("alpha" to 0, "beta" to 20, "rc" to 60).getValue(kind) + n.toInt()
        } ?: if (pre.isEmpty()) 99 else 0
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull()
            ?: ((vMaj.toInt() * 10000 + vMin.toInt() * 100 + vPat.toInt()) * 100 + stage)
        versionName = ver
        // 检查更新用的仓库（owner/name）：CI 里自动取当前仓库，本地构建为空 = 不检查
        buildConfigField("String", "UPDATE_REPO", "\"" + (System.getenv("GITHUB_REPOSITORY") ?: "") + "\"")
        // 「关于」页显示的构建信息：CI 中为提交号前 7 位与构建日期（UTC），本地构建为 local
        buildConfigField("String", "GIT_SHA", "\"" + (System.getenv("GITHUB_SHA")?.take(7) ?: "local") + "\"")
        buildConfigField("String", "BUILD_DATE", "\"" + (System.getenv("BUILD_DATE") ?: "local") + "\"")
    }

    // 签名：提供 SIGNING_KEYSTORE_PATH 等环境变量（CI 中来自仓库 Secrets）时，debug 与 release 均使用固定签名，
    // 各次构建可相互覆盖安装；未提供时 debug 使用 Android 默认调试签名，release 回退到同一调试签名，
    // 以保证 fork 与 Pull Request 的构建也能产出可安装的 APK
    val ks = System.getenv("SIGNING_KEYSTORE_PATH")
    val hasFixedKey = !ks.isNullOrEmpty() && file(ks).exists()
    if (hasFixedKey) {
        signingConfigs {
            create("fixed") {
                storeFile = file(ks)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (hasFixedKey) signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            signingConfig = signingConfigs.getByName(if (hasFixedKey) "fixed" else "debug")
            // R8 代码压缩与优化、未用资源移除；不做名称混淆。保留规则见 proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }

    // 界面截图测试（Robolectric + Roborazzi）需要真实资源；截图写入 build/outputs/roborazzi
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { it.systemProperty("roborazzi.test.record", "true") }
        }
    }

    // 协程调试探针元数据仅供调试器使用，不打入安装包
    packaging { resources { excludes += "DebugProbesKt.bin" } }

    // 可选扩展源码（如自定义数据源）：目录存在时参与编译，见 docs/DATA_SOURCE.md
    if (file("src/extra").exists()) {
        sourceSets["main"].java.srcDir("src/extra/java")
        sourceSets["main"].assets.srcDir("src/extra/assets")
        sourceSets["test"].java.srcDir("src/extra/test")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // 恢复码二维码的生成与识别（仅核心库，不含相机组件）
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // 界面截图测试，仅在 debug 单元测试中运行（src/testDebug）
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.46.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.46.1")
    testImplementation(platform("androidx.compose:compose-bom:2025.06.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
