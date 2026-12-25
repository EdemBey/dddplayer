import java.io.ByteArrayOutputStream

// Функция для безопасного выполнения команд через Providers API (совместимо с Gradle 8+)
fun getGitOutput(vararg command: String): String {
    return try {
        providers.exec {
            commandLine(*command)
            isIgnoreExitValue = true // Не ломать сборку, если git вернет ошибку (например, нет тегов)
        }.standardOutput.asText.get().trim()
    } catch (e: Exception) {
        ""
    }
}

val gitVersionCode: Int by lazy {
    // Используем HEAD, так как origin/main может быть не обновлен локально
    val output = getGitOutput("git", "rev-list", "--count", "HEAD")
    output.toIntOrNull() ?: 1
}

val gitVersionName: String by lazy {
    // В CI релиз собирается с тега: берем его, ведь на одном коммите может быть несколько тегов
    if (System.getenv("GITHUB_REF_TYPE") == "tag") {
        System.getenv("GITHUB_REF_NAME")?.takeIf { it.isNotBlank() }
            ?.let { return@lazy it.replaceFirst("^(lite-)?v".toRegex(), "") }
    }
    val output = getGitOutput("git", "describe", "--tags", "--dirty")

    // Если тегов нет (ошибка fatal или пусто), берем короткий хеш коммита
    if (output.isEmpty() || output.contains("fatal") || output.contains("не найдены")) {
        val commitHash = getGitOutput("git", "rev-parse", "--short", "HEAD")
        // Возвращаем временную версию, пока вы не создадите тег
        if (commitHash.isNotEmpty()) "0.0.1-dev-$commitHash" else "0.0.1"
    } else {
        output.replaceFirst("^(lite-)?v".toRegex(), "")
    }
}

// Ключ подписи релиза из переменных окружения (CI, см. .github/workflows/release.yml).
// Путь KEYSTORE_FILE - относительно модуля app (например, keystore/release.jks).
// Без переменных релиз собирается неподписанным, как раньше.
fun envOrNull(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

val releaseKeystorePath: String? = envOrNull("KEYSTORE_FILE")

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "top.rootu.dddplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.edembey.dddplayer.lite" // installs next to the main app
        minSdk = 19
        multiDexEnabled = true
        targetSdk = 34
        versionCode = gitVersionCode
        versionName = gitVersionName
        // Выводим в консоль при сборке
        println("Building Version: $versionName ($versionCode)")

        ndk { abiFilters += listOf("armeabi-v7a", "x86") } // no 64-bit Android 4.4 exists
        vectorDrawables.useSupportLibrary = false // Android 4.4 cannot draw vectors: the build makes PNGs
    }

    buildFeatures {
        buildConfig = true
        viewBinding = false
    }

    signingConfigs {
        releaseKeystorePath?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = envOrNull("KEYSTORE_PASSWORD")
                keyAlias = envOrNull("RELEASE_SIGN_KEY_ALIAS")
                keyPassword = envOrNull("RELEASE_SIGN_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseKeystorePath != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions {
        unitTests {
            // Robolectric: Android API (Uri, SharedPreferences, org.json) в JVM тестах
            isIncludeAndroidResources = true
        }
    }
    packaging {
        resources {
            // BouncyCastle (зависимость smbj) - multi-release jar с манифестами OSGi
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
        jniLibs {
            // Нативные библиотеки сжаты в APK: libtorrent4j ~16 МБ на ABI, без сжатия APK вырос бы на ~60 МБ
            useLegacyPackaging = true
        }
    }
    lint {
        disable.add("MissingTranslation")
        disable.add("UnsafeOptInUsageError")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("androidx.multidex:multidex:2.0.1")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.leanback)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.okhttp)
    compileOnly("org.checkerframework:checker-qual:3.43.0") // annotations of the FFmpeg extension sources
    compileOnly("com.google.errorprone:error_prone_annotations:2.15.0")
    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm)
    implementation(libs.libtorrent4j.android.x86)
    implementation(libs.smbj)
    implementation(libs.conscrypt) // TLS 1.2 and AES-GCM for Android 4.4

    // Media3 dependencies
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.session)
    implementation(libs.media3.decoder)
    implementation(libs.media3.common)
    implementation(libs.media3.container)
    implementation(libs.media3.extractor)
    // Media3 Extensions (HLS, DASH, RTSP)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.exoplayer.smoothstreaming)
    implementation(libs.media3.exoplayer.rtsp)

    // Room Database
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Для загрузки изображений
    implementation(libs.coil)

    // поиск утечек

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

configurations.all {
    resolutionStrategy.force("com.squareup.okhttp3:okhttp:3.12.13")
}

// Robolectric brings its own Conscrypt for the JVM; the Android one has no native library there
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}
