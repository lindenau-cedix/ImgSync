plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.imgsync.client"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.imgsync.client"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") { java.srcDirs("src/main/kotlin") }
        getByName("test") { java.srcDirs("src/test/kotlin") }
    }

    testOptions {
        unitTests.all {
            it.testLogging {
                events("passed", "skipped", "failed")
            }
            // Lets the contract test reach a real imgsyncd (see ServerContractTest).
            val e2eUrl = (findProperty("imgsyncE2eUrl") as String?) ?: System.getenv("IMGSYNC_E2E_URL")
            val e2eClientId = (findProperty("imgsyncE2eClientId") as String?) ?: System.getenv("IMGSYNC_E2E_CLIENT_ID")
            val e2eClientSecret = (findProperty("imgsyncE2eClientSecret") as String?) ?: System.getenv("IMGSYNC_E2E_CLIENT_SECRET")
            if (e2eUrl != null) it.environment("IMGSYNC_E2E_URL", e2eUrl)
            if (e2eClientId != null) it.environment("IMGSYNC_E2E_CLIENT_ID", e2eClientId)
            if (e2eClientSecret != null) it.environment("IMGSYNC_E2E_CLIENT_SECRET", e2eClientSecret)
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    testImplementation("junit:junit:4.13.2")
    // Real org.json on the JVM classpath (the android.jar stub throws).
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
