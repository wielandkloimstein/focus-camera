plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Jeder GitHub-Build bekommt eine höhere Nummer, damit Updates sich drüber installieren.
val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.wielandkloimstein.focus"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wielandkloimstein.focus"
        minSdk = 34
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
    }

    signingConfigs {
        // Signaturschlüssel kommt aus GitHub Secrets (nie im Repository). Lokal ohne Schlüssel: unsigniertes Release.
        val ks = System.getenv("FOCUS_KEYSTORE_FILE")
        if (ks != null) create("release") {
            storeFile = file(ks)
            storePassword = System.getenv("FOCUS_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("FOCUS_KEY_ALIAS")
            keyPassword = System.getenv("FOCUS_KEY_PASSWORD")
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        getByName("debug") {
            signingConfig = signingConfigs.findByName("release")
        }
    }

    // Review (✅ 2026-12-09 18:58): Android Lint läuft in der CI mit; Befunde stehen im Bericht (Artefakt), brechen den Build nicht ab
    lint {
        abortOnError = false
        checkReleaseBuilds = false
        textReport = true
        textOutput = file("build/reports/lint-results.txt")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
