import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// 发布版本与安装构建号独立维护，不依赖 Git 历史或本机环境。
// 发布时运行：python3 tools/bump-version.py android patch|minor|major（仓库根目录）。
// 普通构建只读配置；缺失/格式错误必须失败，不能静默退回低版本。
val dshVersionFile = rootProject.file("version.properties")
require(dshVersionFile.isFile) { "缺少 android/version.properties，不能确定发布版本" }
val dshVersionProperties = Properties().apply {
    dshVersionFile.inputStream().use { load(it) }
}
val dshVersionName = dshVersionProperties.getProperty("versionName")
    ?: error("android/version.properties 缺少 versionName")
require(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matches(dshVersionName)) {
    "versionName 必须为非负整数 major.minor.patch，不允许前导零"
}
val dshVersionCode = dshVersionProperties.getProperty("versionCode")?.toIntOrNull()
    ?: error("android/version.properties 的 versionCode 必须为整数")
require(dshVersionCode in 1..2_100_000_000) { "versionCode 必须在 1..2100000000 内" }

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
        // 密码优先级：DSH_KEYSTORE_PASS / DSH_KEY_PASS 环境变量 > local.properties 同名键。
        // local.properties 已被 .gitignore 忽略，密码只能放在那里或环境变量里，
        // 绝不能写进本文件 —— 那会把凭据带进仓库历史（bd01c61 就是在清理这种残留）。
        // 换机器构建（如服务器）时用环境变量或 local.properties 指到本地那份副本，
        // 绝不能让 Gradle 自动生成 debug.keystore —— 签名不同会装不上去。
        create("dsh") {
            val fallback = "/storage/emulated/0/MT2/keystore/qianxue.jks"
            val propsFile = rootProject.file("local.properties")
            val props = Properties()
            if (propsFile.exists()) {
                propsFile.inputStream().use { props.load(it) }
            }
            fun secret(envKey: String, propKey: String): String? =
                System.getenv(envKey)?.takeIf { it.isNotBlank() }
                    ?: props.getProperty(propKey)?.takeIf { it.isNotBlank() }
            storeFile = rootProject.file(
                System.getenv("DSH_KEYSTORE") ?: props.getProperty("dsh.keystore") ?: fallback
            )
            storePassword = secret("DSH_KEYSTORE_PASS", "dsh.storePassword")
            keyAlias = System.getenv("DSH_KEY_ALIAS") ?: "qianxue"
            keyPassword = secret("DSH_KEY_PASS", "dsh.keyPassword")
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
    implementation(project(":feature:recurrence"))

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
