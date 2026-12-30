import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Only explicitly requested personal builds may include a live Mac pairing key.
val buildPersonal = providers.gradleProperty("passportPersonalBuild").orNull == "true"
val phoneFields = mapOf(
    "FEISHU_APP_ID" to "feishu.appId",
    "FEISHU_APP_SECRET" to "feishu.appSecret",
    "FEISHU_GROUP_WEBHOOK" to "feishu.groupWebhook",
    "FEISHU_FLASH_GROUP_CHAT_ID" to "feishu.flashGroupChatId",
    "FEISHU_PAIPAI_P2P_CHAT_ID" to "feishu.paipaiP2pChatId",
    "BADGE_NFC_URL" to "badge.nfcUrl",
    "WIFI_CHEER_SSID" to "wifi.cheerSsid"
)

fun readDefaults(file: File) = Properties().apply {
    if (file.isFile) file.reader(Charsets.UTF_8).use { load(it) }
}

fun stringLiteral(value: String): String {
    require(value.none { it.isISOControl() }) { "Invalid control character in an Android default" }
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

val localDefaults = readDefaults(rootProject.file("local.properties"))

android {
    namespace = "com.folotoy.passportrecorder"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.folotoy.passportrecorder"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.0.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        phoneFields.keys.forEach { buildConfigField("String", it, "\"\"") }
        buildConfigField("String", "BRIDGE_PAIRING_KEY", "\"\"")
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        debug {
            phoneFields.forEach { (field, property) ->
                buildConfigField("String", field, stringLiteral(localDefaults.getProperty(property, "")))
            }
        }
        if (buildPersonal) {
            create("personal") {
                // Keep the historical debug app ID and certificate to upgrade in place.
                isDebuggable = false
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += "release"
                versionNameSuffix = "-personal"
                val home = System.getenv("AI_PASSPORT_HOME")?.takeIf { it.isNotBlank() }
                    ?: File(System.getProperty("user.home"), ".ai-passport").path
                val config = System.getenv("AI_PASSPORT_CONFIG")?.takeIf { it.isNotBlank() }
                    ?.let { File(it) } ?: File(home, "config.properties")
                val mac = readDefaults(config)
                val pairingKey = mac.getProperty("bridge.pairingKey", "").trim()
                // Read the entire route from one account. Never mix a different bot with the key.
                phoneFields.forEach { (field, property) ->
                    val value = if (property.startsWith("feishu.")) {
                        mac.getProperty(property, "").trim().takeUnless { it.startsWith("<") }.orEmpty()
                            .ifBlank { localDefaults.getProperty(property, "").trim() }
                    } else localDefaults.getProperty(property, "")
                    if (property in setOf("feishu.groupWebhook", "feishu.flashGroupChatId")) {
                        require(value.isNotBlank()) { "Missing $property in the Mac bridge config" }
                    }
                    buildConfigField("String", field, stringLiteral(value))
                }
                buildConfigField("String", "BRIDGE_PAIRING_KEY", stringLiteral(pairingKey))
            }
        }
        // Installable for local sharing. Use the release variant with your own signing key for publication.
        create("share") {
            applicationIdSuffix = ".share"
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
