import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// ---- 自动版本号 -------------------------------------------------------------
//
// 不再手写死。versionCode 必须单调递增才能覆盖安装，所以取「改动过 android/ 的提交数」：
// 它只会向上长，而且和代码一一对应——同一个 versionCode 必然对应同一段历史，
// 排查问题时报个版本号就能定位到具体提交。
//
// 取不到 git（在没装 git 的环境里构建）时退回 1 / 0.1.1，不让构建因此失败。
// 注意：未提交的改动不会推高版本号（构建的是哪个提交，报的就是哪个版本）。
val dshRepoRoot: File? = generateSequence(rootProject.rootDir) { it.parentFile }
    .firstOrNull { File(it, ".git").exists() }

val dshVersionCode: Int = if (dshRepoRoot == null) {
    1
} else {
    runCatching {
        providers.exec {
            workingDir = dshRepoRoot
            commandLine("git", "rev-list", "--count", "HEAD", "--", "android")
        }.standardOutput.asText.get().trim().toInt().coerceAtLeast(1)
    }.getOrDefault(1)
}

val dshVersionName: String = "0.1.$dshVersionCode"

android {
    namespace = "com.todo.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.todo.android"
        minSdk = 26
        targetSdk = 37
        versionCode = dshVersionCode
        versionName = dshVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // 统一签名：debug 与 release 共用同一个 keystore，保证两者能互相覆盖安装。
        // 路径优先级：DSH_KEYSTORE 环境变量 > local.properties 的 dsh.keystore > 手机默认路径。
        // 换机器构建（如服务器）时用环境变量或 local.properties 指到本地那份副本，
        // 绝不能让 Gradle 自动生成 debug.keystore —— 签名不同会装不上去。
        create("dsh") {
            val fallback = "/storage/emulated/0/MT2/keystore/qianxue.jks"
            val propsFile = rootProject.file("local.properties")
            val fromProps: String? = if (propsFile.exists()) {
                val props = Properties()
                propsFile.inputStream().use { props.load(it) }
                props.getProperty("dsh.keystore")
            } else {
                null
            }
            storeFile = rootProject.file(System.getenv("DSH_KEYSTORE") ?: fromProps ?: fallback)
            storePassword = System.getenv("DSH_KEYSTORE_PASS") ?: "REMOVED_SECRET"
            keyAlias = System.getenv("DSH_KEY_ALIAS") ?: "qianxue"
            keyPassword = System.getenv("DSH_KEY_PASS") ?: "REMOVED_SECRET"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("dsh")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("dsh")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:data"))
    implementation(project(":core:network"))
    implementation(project(":core:sync"))
    implementation(project(":core:dsh"))
    implementation(project(":core:designsystem"))
    implementation(project(":core:ai"))
    implementation(project(":core:reminder"))
    implementation(project(":feature:ai"))
    implementation(project(":feature:widget"))
    implementation(project(":feature:ime"))
    implementation(project(":feature:tasks"))
    implementation(project(":feature:detail"))
    implementation(project(":feature:calendar"))
    implementation(project(":feature:stats"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:members"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
