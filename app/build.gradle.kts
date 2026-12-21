import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

/*
 * 正式版签名材料放在工程根目录的 keystore.properties（已被 .gitignore 忽略）：
 *   storeFile=release.jks
 *   storePassword=...
 *   keyAlias=...
 *   keyPassword=...
 * 文件不存在时 release 仍然可以 assemble（产出 unsigned APK），
 * 只是不能直接安装/上架；需要正式包时再补这个文件。
 */
val keystorePropertiesFile = rootProject.file("keystore.properties")

val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.android.taskmanager"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.android.taskmanager"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        /*
         * AdbShellServer 在 App 的 classes.dex 里，由 app_process 直接加载 base.apk。
         * 这个类必须留在主 dex：项目开启 native multidex 后会拆出 classes2.dex…
         * 而 app_process 的 PathClassLoader 只可靠地读主 classes.dex。
         */
        multiDexEnabled = true
        multiDexKeepFile = file("main-dex-list.txt")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // 调试版：保留调试符号与断点能力，不做 R8 优化。
        debug {
            isDebuggable = true
            optimization {
                enable = false
            }
        }

        // 正式发布版：开启 R8 全量优化；对外发布只使用这一份产物。
        release {
            isDebuggable = false
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            optimization {
                enable = true
                // 注意：不要在这里设置 packageScope。
                // packageScope 会启用 R8 的 gradual shrinking（实验特性），
                // 只对列出的包做重命名/合并，跨包继承时会在运行时抛
                // IllegalAccessError（Class kotlin.collections.b extended by class yc is inaccessible）。
                // 不设置时默认作用域是 "**"，即标准 R8 全量优化。
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
        aidl = true
    }

    /*
     * 没有这一段，Android Studio 的"一键构建"会直接失败：
     *
     *   Could not create task ':app:generateDebugComposePreviewRunfiles'.
     *
     * 这个 task 是 AGP 给 compose=true 注册的 Compose Preview 支撑任务，与项目里
     * 是否还保留 @Preview 函数无关。它在创建时就要拿"单元测试的 Android 资源"
     * （R 表 / 资源 jar）作为输入。默认 testOptions 不生成这些资源，于是 task 创建阶段
     * 就抛错 —— 而 Android Studio 点 Build 时会**实例化全部 task**（命令行只实例化实际要跑的），
     * 所以命令行构建正常、Studio 却 2~3 秒内 BUILD FAILED。
     *
     * 打开 isIncludeAndroidResources 后单元测试变体也会生成资源，task 能正常创建。
     */
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

/*
 * 关于 Android Studio"一键构建"在 2~3 秒内 BUILD FAILED 的两个根因（都已修，勿回退）：
 *
 * 1) generate<变体>ComposePreviewRunfiles —— AGP 只要见到 buildFeatures.compose = true，就会给
 *    **每一个变体**注册这个 Compose Preview 的支撑 task（已删掉预览代码与 tooling 依赖也一样，
 *    触发条件是 compose=true 本身）。而它的 CreationAction 在"配置阶段"
 *    就要求该变体存在单元测试组件（Preview 要用 unit test 资源 APK 喂 Layoutlib）。
 *    命令行构建只实例化真正要跑的那个变体，所以命令行一直正常、Studio 点 Build 必崩。
 *    → 修法：gradle.properties 里 android.onlyEnableUnitTestForTheTestedBuildType=false，
 *      让所有变体（含 release）都带单元测试组件；再配合下面的 isIncludeAndroidResources。
 *
 * 2) AAPT2 / CMake daemon 启动失败 —— 是 Gradle daemon 把提交内存吃满后子进程起不来，
 *    不是代码问题。构建完执行 gradlew.bat --stop 即可。
 */
dependencies {
    // Compose BOM：统一管理 Compose 组件版本
    implementation(platform(libs.androidx.compose.bom))

    // Activity Compose
    implementation(libs.androidx.activity.compose)

    // Compose UI
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)

    // Material 3
    implementation(libs.androidx.compose.material3)

    // Material Icons
    implementation(libs.androidx.compose.material.icons.extended)

    // Lifecycle
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // 单元测试 / 仪器测试
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
}

// ELF 后端（task_backend）的 native 构建配置：Linux 侧数据采集依赖它
android {
    defaultConfig {
        ndk {
            // 真机（arm64）+ x86_64 模拟器都要能装，两种 ABI 的 native 库都会打进 APK
            abiFilters.addAll(listOf("arm64-v8a", "x86_64"))
        }

        externalNativeBuild {
            cmake {
                targets += "task_backend"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    packaging {
        jniLibs {
            // 使用提取式打包
            useLegacyPackaging = true

            // 避免 Gradle 对我们的 ELF 进行调试符号剥离
            keepDebugSymbols += "**/libtask_backend.so"
        }
    }
}

// Shizuku 支持
dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // IShizukuService / IRemoteProcess 的 AIDL 桩：Shizuku 13.x 把 newProcess 收进了
    // 服务内部的 AIDL，公开的 Shizuku 类里已经没有起进程的入口，只能从这一层拿远程进程
    // （详见 ShizukuManager.newShellProcess 的注释）。
    implementation("dev.rikka.shizuku:aidl:13.1.5")
}

/*
 * 本项目的 ELF 由 CMake 直接输出到 src/main/jniLibs/<abi>/（见 cpp/CMakeLists.txt），
 * 而 AGP 的 merge*JniLibFolders 把 jniLibs 当"静态输入"。两个任务默认可以在同一步
 * 并行执行，于是会出现两类问题：
 *   1) merge 在 CMake 还在写临时文件时去算哈希，报 Failed to create MD5 hash /
 *      "拒绝访问" 而整次构建失败；
 *   2) 即使没报错，merge 也可能按上一次构建结束时的 jniLibs 内容做快照，把旧的
 *      ELF 打进 APK，真机跑的还是旧逻辑，Kotlin 侧改动却正常。
 *
 * 修复：给每个变体的 merge<Variant>JniLibFolders 显式加上依赖，等该变体的全部
 * buildCMake<Variant>[...] 完成后再让它快照/合并。这样只改 C 源码时一次构建即可；
 * 改完仍建议比对 APK 内 lib/<abi>/libtask_backend.so 与 jniLibs 下同名文件的哈希。
 */
tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("JniLibFolders")
}.configureEach {
    val variant = name.removePrefix("merge").removeSuffix("JniLibFolders")

    dependsOn(tasks.matching { it.name.startsWith("buildCMake$variant") })
}

/*
 * 关于命令行构建与 Android Studio 共存 —— 用脚本构建时必读。
 *
 * 症状：命令行 `gradlew assembleDebug` 成功之后，回到 Android Studio 点 Build，
 *      2~3 秒内直接 BUILD FAILED，报两处：
 *        :app:processDebugResources  AAPT2 ... Daemon startup failed
 *                                    IOException: Process unexpectedly exit
 *        :app:buildCMakeDebug[abi]   ProcessException: C++ build system [build] failed
 *      两者都没有任何子进程的 stderr —— 因为 aapt2.exe / ninja.exe 根本没起来。
 *
 * 原因不是代码，是 **Gradle daemon 残留吃掉了提交内存**：
 *      - org.gradle.jvmargs 是 -Xmx2048m（见根目录 gradle.properties），
 *        命令行构建会留下一个常驻 daemon（实测驻留约 0.9~1.1 GB），
 *        Studio 自己还有一个；两个 daemon 加起来 ≈ 2 GB；
 *      - 本机 16 GB 物理 + 13 GB pagefile，提交上限约 29.5 GB，
 *        其余进程（Studio 约 3 GB、系统与工具）把已提交推到 26 GB 以上；
 *      - Studio 再构建时要额外起 Kotlin daemon / worker / aapt2 daemon ×2 /
 *        ninja ×2，CreateProcess 在提交内存到顶时直接失败，
 *        于是两个 native 任务在同一轮里同时"启动即退出"。
 *
 * 做法（脚本 / 命令行构建收尾必须执行）：
 *      gradlew.bat --stop
 *      实测能释放约 2.4 GB 提交内存（26.5 GB -> 24.1 GB，物理空闲 0.8 GB -> 2.9 GB）。
 *      之后再从 Studio 构建即可恢复正常。
 *
 * 不要做的：靠加大 -Xmx 或开 org.gradle.parallel 来"解决"——那只会让峰值更高。
 */
