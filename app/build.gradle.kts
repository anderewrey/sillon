plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

import java.util.Properties

// Identifiants de signature : jamais dans le dépôt. On cherche d'abord à la racine du projet, puis dans
// ~/.sillon-signing/ (voir README). Sans eux, la variante release est construite non signée.
val signingProps = Properties().apply {
    listOf(
        rootProject.file("keystore.properties"),
        File(System.getProperty("user.home"), ".sillon-signing/keystore.properties"),
    ).firstOrNull { it.exists() }?.inputStream()?.use { load(it) }
}

// dsm-client (spike, step 1a): built by scripts/build-dsm-client.sh into .dsm-client/ at the root.
val dsmClientDir = rootProject.file(".dsm-client")
// The Android component of the certificate verifier must match the Rust crate version exactly.
val rustlsVerifierAndroidVersion: String = File(dsmClientDir, "Cargo.lock").let { lock ->
    if (!lock.exists()) error("dsm-client is not built: run scripts/build-dsm-client.sh <dsm-client checkout>")
    val lines = lock.readLines()
    val idx = lines.indexOfFirst { it.trim() == "name = \"rustls-platform-verifier-android\"" }
    lines.drop(idx + 1).first { it.trim().startsWith("version = ") }.substringAfter('"').substringBefore('"')
}

// Permet d'installer une variante de test à côté de l'application principale : -PappIdSuffix=.test
val appIdSuffix = providers.gradleProperty("appIdSuffix").getOrElse("")

android {
    namespace = "io.github.inobody92.sillon"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.inobody92.sillon$appIdSuffix"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        versionName = "1.7.0"
    }

    signingConfigs {
        if (signingProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Which code wrote a shared log (test screen).
            val dsmCommit = File(dsmClientDir, "COMMIT").takeIf { it.exists() }?.readText()?.trim()?.take(7) ?: "?"
            resValue("string", "dsm_client_commit", dsmCommit)
            resValue("string", "sillon_commit", System.getenv("GITHUB_SHA")?.take(7) ?: "local")
        }
        release {
            // Code réduit et obfusqué, ressources inutilisées retirées : APK plus léger et plus rapide.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(File(dsmClientDir, "jniLibs"))
            java.srcDir(File(dsmClientDir, "kotlin"))
        }
        // SENSITIVE when on: the log then tells the real names of folders and files. See PlayerTrace.
        getByName("debug") {
            val trace = providers.gradleProperty("tracePlayers").getOrElse("false").toBoolean()
            java.srcDir(if (trace) "src/traceOn/java" else "src/traceOff/java")
        }
    }
    testOptions {
        // Les classes Android (Log, Uri…) renvoient des valeurs neutres dans les tests exécutés sur l'ordinateur.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)
    implementation(libs.okhttp)
    // dsm-client runtime: JNA for the UniFFI bindings, Android part of the certificate verifier.
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("org.rustls:rustls-platform-verifier:$rustlsVerifierAndroidVersion")
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.datasource.okhttp)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.reorderable)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    // org.json réel : celui d'Android n'est qu'une coquille vide dans les tests sur ordinateur.
    testImplementation(libs.json)
    testImplementation(libs.kotlinx.coroutines.test)
}
