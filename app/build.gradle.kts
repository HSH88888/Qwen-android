plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.hsh.qwen35"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hsh.qwen35"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        resourceConfigurations += listOf("ko", "en")
        // 런타임(.so)은 폰(arm64)에만 싣는다 — 48MB 짜리 네이티브라 다른 ABI 는 만들지 않는다
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        // 키스토어는 저장소에 올리지 않는다(.gitignore). 자동 빌드에서는 비밀값
        // KEYSTORE_BASE64 로 되살린다. 키가 없으면 서명 없이 빌드하고 경고를 남긴다.
        create("q35") {
            storeFile = file("qwen35.keystore")
            storePassword = "qwen352026"
            keyAlias = "qwen35"
            keyPassword = "qwen352026"
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        getByName("debug") {
            if (file("qwen35.keystore").exists()) signingConfig = signingConfigs.getByName("q35")
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            // R8 은 JNI 호출을 볼 수 없다 — rustls-platform-verifier 의 Kotlin 쪽
            // (org.rustls.platformverifier.CertificateVerifier)이 지워지면
            // 인증서 검증 순간 앱이 panic 한다. proguard-rules.pro 에 keep 규칙을 둔다.
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (file("qwen35.keystore").exists()) signingConfig = signingConfigs.getByName("q35")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.maxParallelForks = 1
            it.jvmArgs("-XX:ActiveProcessorCount=2", "-XX:MaxMetaspaceSize=512m", "-Xmx1500m")
            System.getenv("HOME")?.let { h -> it.systemProperty("user.home", h) }
            it.maxHeapSize = "2g"
            val tmp = file("$rootDir/build/tmp-test").apply { mkdirs() }
            it.systemProperty("java.io.tmpdir", tmp.absolutePath)
            // Robolectric 의 android-all jar — 있으면 그것만 쓰고(오프라인), 없으면(CI 첫 빌드) 받아 오게 둔다
            val robodir = file("$rootDir/build/robolectric").apply { mkdirs() }
            val hasRoboJar = robodir.listFiles()?.any { it.name.endsWith(".jar") } == true
            it.systemProperty("robolectric.dependency.dir", robodir.absolutePath)
            it.systemProperty("robolectric.offline", if (hasRoboJar) "true" else "false")
        }
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(bom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    /**
     * rustls-platform-verifier 의 **Kotlin 쪽 짝**.
     *
     * Rust 크레이트(rustls-platform-verifier 0.7.1)는 안드로이드에서 인증서 검증을 할 때
     * `org.rustls.platformverifier.CertificateVerifier` 클래스를 JNI 로 부른다. 그것이
     * 이 AAR 안에 있다. 버전은 Cargo 쪽 짐크레이트(rustls-platform-verifier-android)와
     * 같아야 해서(0.2.0) 손으로 적어 둔다 — 올릴 때는 vlm/Cargo.lock 의 그 값을 본다.
     */
    implementation("org.rustls:rustls-platform-verifier:0.2.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation(bom)
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
