import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val feishuAppId = (localProps.getProperty("feishu.appId") ?: "").replace("\"", "\\\"")
val feishuAppSecret = (localProps.getProperty("feishu.appSecret") ?: "").replace("\"", "\\\"")
val feishuGroupWebhook = (localProps.getProperty("feishu.groupWebhook") ?: "").replace("\"", "\\\"")
val feishuPaipaiP2pChatId = (localProps.getProperty("feishu.paipaiP2pChatId") ?: "").replace("\"", "\\\"")
val badgeNfcUrl = (localProps.getProperty("badge.nfcUrl") ?: "").replace("\"", "\\\"")
val wifiCheerSsid = (localProps.getProperty("wifi.cheerSsid") ?: "").replace("\"", "\\\"")

android {
    namespace = "com.folotoy.passportrecorder"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.folotoy.passportrecorder"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "FEISHU_APP_ID", "\"$feishuAppId\"")
        buildConfigField("String", "FEISHU_APP_SECRET", "\"$feishuAppSecret\"")
        buildConfigField("String", "FEISHU_GROUP_WEBHOOK", "\"$feishuGroupWebhook\"")
        buildConfigField("String", "FEISHU_PAIPAI_P2P_CHAT_ID", "\"$feishuPaipaiP2pChatId\"")
        buildConfigField("String", "BADGE_NFC_URL", "\"$badgeNfcUrl\"")
        buildConfigField("String", "WIFI_CHEER_SSID", "\"$wifiCheerSsid\"")
        vectorDrawables {
            useSupportLibrary = true
        }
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
