plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gcammod.cameralogger"
    // Shevery's AAR is built against API 36, so this must match its minCompileSdk.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gcammod.cameralogger"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "1.1.0"
        buildConfigField("boolean", "HEADLESS", "true")
    }

    signingConfigs {
        create("release") {
            // Populated by CI from repository secrets; never committed.
            val storePath = System.getenv("SIGNING_STORE_FILE")
            if (storePath != null) {
                storeFile = file(storePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (System.getenv("SIGNING_STORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    // Shevery native privilege API. It also embeds the legacy rikka.shizuku.* classes,
    // so no separate Shizuku dependency is needed.
    //
    // 14.7.0-dev.2 is the newest published build. The stable 14.6.x line predates the
    // IPC hardening in 14.7 (restricted binder delivery UIDs, callingUid validation), and
    // the server on this device is 15.0.r1102, which only talks the newer protocol.
    implementation("com.hamondev.shevery.api:api:14.7.0-dev.2")
    implementation("com.hamondev.shevery.api:provider:14.7.0-dev.2")
}
