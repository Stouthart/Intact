import java.util.Properties

plugins {
    id("com.android.application")
}

layout.buildDirectory = layout.projectDirectory.dir("build.nosync") // iCloud Drive skips .nosync names.

// The native part, one C file, built by the NDK's compiler itself: Homebrew's NDK (cask android-ndk), or the one
// ndk.bin in local.properties names. For 64-bit ARM alone, as the phones it is written for. SoPlay's file as it is,
// under SoPlay's name.
val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
val ndkBin = local.getProperty("ndk.bin") ?: "/opt/homebrew/share/android-ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin"
val nativeLibs = layout.buildDirectory.dir("native")
val native = tasks.register<Exec>("native") {
    val source = layout.projectDirectory.file("src/main/c/direct.c")
    val lib = nativeLibs.map { it.file("arm64-v8a/libsoplay.so") }
    inputs.file(source)
    outputs.file(lib)
    doFirst { lib.get().asFile.parentFile.mkdirs() }
    commandLine(
        "$ndkBin/clang", "--target=aarch64-linux-android34", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra",
        "-Wno-unused-parameter", "-Wl,-s", "-o", lib.get().asFile.path, source.asFile.path, "-llog",
    )
}
tasks.named("preBuild") { dependsOn(native) }

android {
    namespace = "nl.stouthart.intact"
    compileSdk = 37

    defaultConfig {
        applicationId = "nl.stouthart.intact"
        minSdk = 34 // Android 14; tested on 16 (RedMagic Astra) and 17 (S25 Edge).
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add(nativeLibs.get().asFile.path)
        }
    }

    // The release key: its keystore and passwords in keystore.properties beside the project, kept out of git. Without
    // that file, as on another machine, the debug key signs.
    val keystore = rootProject.file("keystore.properties")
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
            signingConfig = signingConfigs.getByName(if (keystore.exists()) "release" else "debug")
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
