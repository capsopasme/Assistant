import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.android.application)
}

// set by CI from the git tag, see .github/workflows/build.yml
val appVersionName: String = providers.gradleProperty("appVersionName").getOrElse("1.0.0-dev")
val appVersionCode: Int = providers.gradleProperty("appVersionCode").getOrElse("1").toInt()

// Release signing comes from the environment (CI decodes the keystore secret into a file).
// Without it, release builds are signed with the debug key so that local builds stay installable.
val signKeyFile: String? = System.getenv("SIGN_KEY_FILE")?.takeIf { it.isNotBlank() }

// Native dependencies (MNN, zxing-cpp, llama.cpp), prepared by .github/scripts/build-native-deps.sh
val nativeDeps = rootProject.layout.projectDirectory.dir("third_party").asFile

android {
    namespace = "io.github.capsopasme.assistant"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.capsopasme.assistant"
        minSdk = 31
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        // the phone is arm64
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DMNN_ROOT=${File(nativeDeps, "mnn/android-arm64-v8a").absolutePath}",
                    "-DZXING_SRC=${File(nativeDeps, "zxing-cpp").absolutePath}",
                    "-DLLAMA_ROOT=${File(nativeDeps, "llama/android-arm64-v8a").absolutePath}",
                )
                cppFlags += listOf("-ffunction-sections", "-fdata-sections")
            }
        }
    }

    // the NDK the native dependencies were built with (CI passes its path)
    // the NDK MNN and llama.cpp are built with too (.github/scripts/build-native-deps.sh reads this line)
    ndkVersion = "28.2.13676358"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // OCR models (fetched by CI into assets/ocr): stored uncompressed, mapped straight from the APK
    androidResources {
        noCompress += "mnn"
    }

    signingConfigs {
        create("release") {
            if (signKeyFile != null) {
                storeFile = file(signKeyFile)
                keyAlias = System.getenv("SIGN_KEY_ALIAS")
                keyPassword = System.getenv("SIGN_KEY_PWD")
                storePassword = System.getenv("SIGN_STORE_PWD")?.takeIf { it.isNotEmpty() }
                    ?: System.getenv("SIGN_KEY_PWD")
                System.getenv("SIGN_STORE_TYPE")?.takeIf { it.isNotEmpty() }?.let { storeType = it }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName(if (signKeyFile != null) "release" else "debug")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/*.version",
                "/META-INF/androidx/**",
                // Bouncy Castle: tables for post-quantum algorithms (megabytes), and its OSGi / provider metadata
                "/org/bouncycastle/**",
                "/META-INF/versions/**",
                "/DebugProbesKt.bin",
                "/kotlin-tooling-metadata.json",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.material)
    // Ed25519 signatures for the weather service's tokens; only those classes are left after R8
    implementation(libs.bouncycastle)

    testImplementation(libs.junit)
    testImplementation(libs.json)
}
