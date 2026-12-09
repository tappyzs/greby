plugins { id("com.android.application") }

android {
    namespace = "com.tappyzs.greby"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.tappyzs.greby"
        minSdk = 24 // Android 7: every 2019 Huawei runs 9 or 10
        targetSdk = 36
        versionCode = 3
        versionName = "3.0"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") } // v7a: Huawei Y6 2019 runs 32-bit Android
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    // llama.cpp checkout: set llamaDir in ~/.gradle/gradle.properties, or clone it next to this project
                    "-DLLAMA_DIR=" + (project.findProperty("llamaDir") ?: rootProject.file("../llama.cpp").absolutePath).toString().replace('\\', '/'),
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DBUILD_SHARED_LIBS=OFF",
                    "-DLLAMA_BUILD_COMMON=OFF", "-DLLAMA_BUILD_TESTS=OFF", "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF", "-DLLAMA_BUILD_SERVER=OFF", "-DLLAMA_BUILD_APP=OFF",
                    "-DLLAMA_CURL=OFF", "-DLLAMA_OPENSSL=OFF",
                    "-DGGML_NATIVE=OFF", "-DGGML_OPENMP=OFF", "-DGGML_LLAMAFILE=OFF"
                )
            }
        }
    }
    externalNativeBuild { cmake { path("src/main/cpp/CMakeLists.txt"); version = "3.31.6" } }
    buildTypes {
        // release = optimized native code; signed with the debug key so it installs without a Play account
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") }
    }
    androidResources { noCompress += "gguf" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    // offline speech recognition: works without Google's speech service (which errors on Huawei)
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
