plugins {
    id("com.android.application")
}

// Versión: la del repo por defecto. La release de CI la inyecta desde el tag de
// git (-PversionName / -PversionCode), así el APK publicado se identifica solo.
val appVersionName = (findProperty("versionName") as String?) ?: "1.0"
val appVersionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1

// Keystore de firma: solo por entorno, nunca en el repo. Si no está, el release
// se compila igual pero sin firmar (útil para verificar que compila en CI).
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
            // null si no hay keystore → APK sin firmar, no un fallo de build
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}
