import java.util.Properties

plugins {
    id("com.android.application")
}

layout.buildDirectory = layout.projectDirectory.dir("build.nosync") // iCloud Drive skips .nosync names.

// The release key: its keystore and passwords in this file beside the project, kept out of git.
val keystore: File = rootProject.file("keystore.properties")

// The native part, one C file, built by the NDK's compiler itself: Homebrew's NDK (cask android-ndk), or the one
// ndk.bin in local.properties names. For 64-bit ARM alone, as the phones it is written for. SoPlay's file as it is,
// under SoPlay's name.
val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
val ndkBin = local.getProperty("ndk.bin") ?: "/opt/homebrew/share/android-ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin"
val clang = file("$ndkBin/clang")
val nativeLibs = layout.buildDirectory.dir("native")
val native = tasks.register<Exec>("native") {
    val source = layout.projectDirectory.file("src/main/c/direct.c")
    val lib = nativeLibs.map { it.file("arm64-v8a/libsoplay.so") }
    inputs.files(source, clang) // a compiler updated in place builds the library anew
    outputs.file(lib)
    doFirst { lib.get().asFile.parentFile.mkdirs() }
    commandLine(
        clang.path, "--target=aarch64-linux-android34", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra",
        "-Wno-unused-parameter", "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2", // as the NDK's own builds are
        "-Wl,-s", "-o", lib.get().asFile.path, source.asFile.path, "-llog",
    )
}
tasks.named("preBuild") { dependsOn(native) }

android {
    namespace = "nl.stouthart.intact"
    compileSdk = 37

    defaultConfig {
        applicationId = "nl.stouthart.intact"
        minSdk = 34 // Android 14; tested on 16 (RedMagic Astra) and 17 (S25 Edge, Legion Tab).
        targetSdk = 37
        versionCode = 3
        versionName = "2.1"
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add(nativeLibs.get().asFile.path)
        }
    }

    signingConfigs {
        if (keystore.exists()) {
            val k = Properties().apply { keystore.inputStream().use { load(it) } }
            create("release") {
                storeFile = file(k.getProperty("storeFile"))
                storePassword = k.getProperty("storePassword")
                keyAlias = k.getProperty("keyAlias")
                keyPassword = k.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (keystore.exists()) signingConfigs.getByName("release") else null // See the foot
        }
    }

    buildFeatures {
        buildConfig = true // VERSION_NAME for the copyright line, VERSION_CODE for the relay, as compile-time constants.
    }

    packaging {
        // Kotlin's metadata for reflection, which the app doesn't use: about 11 KB of the APK.
        resources {
            excludes += "**/*.kotlin_builtins"
        }
        // The native library deflated, unpacked at install: stored, it's aligned to 16 KB pages, which pads the APK.
        jniLibs {
            useLegacyPackaging = true
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2") // The tests only: nothing of it reaches the APK.
}

// No release without the release key, as on another machine: one signed with the debug key would pass for one.
tasks.matching { it.name == "packageRelease" || it.name == "packageReleaseBundle" }.configureEach {
    val key = keystore
    doFirst { if (!key.exists()) throw GradleException("No ${key.name}: a release needs the release key") }
}
