import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "net.netmonhome.sonda"
    compileSdk = 35

    defaultConfig {
        applicationId = "net.netmonhome.sonda"
        minSdk = 26
        targetSdk = 35
        // stessa versione del server NetMonLight (file VERSION, es. 1.2.20261216.232041): il codice per
        // Android viene da data e ora, così ogni versione nuova è un aggiornamento
        val ver = rootProject.file("VERSION").readText().trim()
        val parts = ver.split(".")
        require(parts.size == 4 && parts[2].length == 8 && parts[3].length == 6) { "VERSION non valido: $ver" }
        versionName = ver
        versionCode = (parts[2].toInt() - 20_000_000) * 100 + parts[3].take(2).toInt()
    }

    // Chiave debug fissa nel repository: senza, ogni macchina (e ogni run della CI) firma con una chiave
    // diversa e Android rifiuta l'aggiornamento («in conflitto con un pacchetto esistente»).
    // È solo la chiave di sviluppo con le password standard di Android: le release usano keystore.properties.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            // È l'APK pubblicato: se fosse «debuggable», da un computer collegato via USB basterebbe
            // `adb shell run-as` per leggere subito config.json (token e password dei router)
            isDebuggable = false
        }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Firma: senza keystore.properties l'APK release resta non firmato (vedi README)
            val props = rootProject.file("keystore.properties")
            if (props.exists()) {
                val p = Properties().apply { props.inputStream().use { load(it) } }
                signingConfig = signingConfigs.create("release") {
                    storeFile = rootProject.file(p.getProperty("storeFile"))
                    storePassword = p.getProperty("storePassword")
                    keyAlias = p.getProperty("keyAlias")
                    keyPassword = p.getProperty("keyPassword")
                }
            }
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
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { test ->
            System.getProperty("netmon.live")?.let { test.systemProperty("netmon.live", it) }
            test.testLogging.showStandardStreams = System.getProperty("netmon.live") != null
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
