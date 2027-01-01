plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.unlockfps.ff"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.unlockfps.ff"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.56.7"
    }

    signingConfigs {
        getByName("debug") {
            val fixedKeystore = file("debug.keystore")
            if (!fixedKeystore.exists()) {
                val certPem = file("signing/cert.pem")
                val keyPem = file("signing/key.pem")
                if (certPem.exists() && keyPem.exists()) {
                    runCatching {
                        ProcessBuilder(
                            "openssl", "pkcs12", "-export",
                            "-in", certPem.absolutePath,
                            "-inkey", keyPem.absolutePath,
                            "-out", fixedKeystore.absolutePath,
                            "-name", "androiddebugkey",
                            "-passout", "pass:android"
                        ).redirectErrorStream(true).start().waitFor()
                    }
                }
            }
            if (fixedKeystore.exists()) {
                storeFile = fixedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        viewBinding = true
    }

    androidResources {
        noCompress += listOf("zip", "apk")
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/INDEX.LIST",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Shizuku SDK (giữ lại làm dự phòng)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Built-in Wireless Debugging (ADB TLS + SPAKE2) — không cần cài app Shizuku/Shizuku Next
    // (X.509 self-signed cert được tạo thuần DER/ASN.1 để tránh xung đột BouncyCastle trên Android)
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    // On-device offline OCR (works across FLAG_SECURE via Shizuku screencap)
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // Encrypted ZIP decryption (ZipCrypto + AES-128/256)
    implementation("net.lingala.zip4j:zip4j:2.11.5")
}
