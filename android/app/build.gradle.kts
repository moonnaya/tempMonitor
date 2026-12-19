import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.moonnaya.tempstation"
    compileSdk = 37
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "io.github.moonnaya.tempstation"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // URL del backend y token de la API, de local.properties (nunca se suben a git).
        // Por defecto, la URL es el PC anfitrión visto desde el emulador.
        val backendUrl = localProperty("tempstation.backendUrl").ifEmpty { "https://10.0.2.2:8000" }
        buildConfigField("String", "BACKEND_URL", "\"${backendUrl.trimEnd('/')}\"")
        buildConfigField("String", "API_TOKEN", "\"${localProperty("tempstation.apiToken")}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}

fun localProperty(name: String): String {
    val file = rootProject.file("local.properties")
    if (!file.exists()) return ""
    val properties = Properties().apply { file.inputStream().use { load(it) } }
    return properties.getProperty(name, "").trim()
}

// Sin la CA o sin token la app no podría conectar: mejor fallar al compilar con un mensaje claro.
tasks.named("preBuild") {
    doFirst {
        if (!file("src/main/res/raw/tempstation_ca.crt").exists()) {
            throw GradleException("Falta res/raw/tempstation_ca.crt: ejecuta scripts/gen-certs.sh <ip-del-pc>")
        }
        if (localProperty("tempstation.apiToken").isEmpty()) {
            throw GradleException("Falta tempstation.apiToken en local.properties (el API_TOKEN de backend/.env)")
        }
    }
}
