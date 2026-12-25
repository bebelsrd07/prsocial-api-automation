plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.prworker.ig"
    compileSdk = 34

    defaultConfig {
        // Android 9 = API 28 : cible le Motorola Moto Z3 Play et plus récent.
        minSdk = 28
        targetSdk = 34
        versionCode = 4
        versionName = "4.0.0"
        applicationId = "com.prworker.ig"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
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

// Aucune dépendance externe : uniquement le framework Android.
// Objectif : APK léger, rapide à compiler, adapté à un téléphone de 4 Go de RAM.
dependencies {
}
