plugins {
    id("com.android.application")
}

// Versión: la del repo por defecto. La release de CI la inyecta desde el tag de
// git (-PversionName / -PversionCode), así el APK publicado se identifica solo.
val appVersionName = (findProperty("versionName") as String?) ?: "1.0"
val appVersionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1

// Keystore de publicación, siempre por entorno y nunca en el repo. Si no está,
// el release se firma con la clave de debug (ver signingConfigs).
val keystorePath = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "dev.jlc.chemwallpaper"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.jlc.chemwallpaper"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild {
            cmake { cppFlags += "-std=c++17" }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        // Clave de debug versionada, con las credenciales estándar de Android
        // (no son secretas). Va en el repo a propósito: la que AGP genera sola
        // vive en ~/.android y sería distinta en cada runner de CI, así que
        // cada release saldría con una firma nueva y no se podría actualizar
        // sobre la anterior.
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sin keystore de publicación se firma con la de debug: el APK de
            // la release se instala igual. Basta con definir KEYSTORE_FILE
            // (y sus tres compañeras) para pasar a firmar de verdad.
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}
