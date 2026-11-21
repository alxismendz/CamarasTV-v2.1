plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firma: se toma de variables de entorno (secretos de GitHub o tu equipo). Nunca se guarda en el repositorio.
// Si no hay clave configurada, el APK se firma con la clave de depuración (instalable, pero cada
// equipo/servidor tiene una distinta y no podrás actualizar encima sin desinstalar).
val keystorePath: String? = System.getenv("CAMARASTV_KEYSTORE")
val hasReleaseKey = keystorePath != null && file(keystorePath).exists()

android {
    namespace = "org.camarastv"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.camarastv"
        minSdk = 21
        targetSdk = 34
        versionCode = 3
        versionName = "2.1"
        // TV box y celulares usan procesadores ARM
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("CAMARASTV_STORE_PASSWORD")
                keyAlias = System.getenv("CAMARASTV_KEY_ALIAS")
                keyPassword = System.getenv("CAMARASTV_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    // Motor propio: RTSP, grabación MKV con audio, descubrimiento ONVIF, audio de retorno
    implementation(project(":core"))
    // VLC para la visualización en vivo y la reproducción de grabaciones
    implementation("org.videolan.android:libvlc-all:3.6.0")
}
