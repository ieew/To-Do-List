plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.todo.android.core.data"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric 会在 user.home 下建下载锁文件；沙箱环境里默认 HOME 只读，
            // 指到可写目录避免 "Couldn't create lock file" 直接把测试判失败。
            it.systemProperty("user.home", System.getenv("TODO_TEST_HOME") ?: System.getProperty("user.home"))
        }
    }

    // 把导出的 schema 当成测试 assets，供 MigrationTestHelper 逐版本校验。
    // 不加这段它只会在 androidTest 里找 assets，Robolectric 单测读不到历史 schema。
    sourceSets {
        getByName("test") {
            assets.srcDir("$projectDir/schemas")
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

// 迁移测试读的是 unit test 的 assets；schema 由 KSP 在编译期写出，
// 干净构建时「合并 assets」可能先跑，导致刚新增的版本号读不到 → 显式建立依赖。
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("UnitTestAssets") }.configureEach {
    dependsOn("kspDebugKotlin")
}

dependencies {
    api(project(":core:domain"))

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    // 迁移测试：Room 的 MigrationTestHelper 需要历史 schema（core/data/schemas）做逐版本校验
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlinx.coroutines.test)
}
