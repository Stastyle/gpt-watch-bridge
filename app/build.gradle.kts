import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: the key and its passwords live outside git, in ./keystore.properties
// (copy keystore.properties.example). Without that file the release APK is UNSIGNED.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) keystorePropertiesFile.inputStream().use { load(it) }
}

fun keystoreProperty(name: String): String =
    keystoreProperties.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw GradleException("${keystorePropertiesFile.path}: $name is missing or empty.")

android {
    namespace = "com.stastyle.gptwatchbridge"
    compileSdk = 35

    signingConfigs {
        if (keystorePropertiesFile.isFile) {
            create("release") {
                storeFile = rootProject.file(keystoreProperty("storeFile"))
                storePassword = keystoreProperty("storePassword")
                keyAlias = keystoreProperty("keyAlias")
                keyPassword = keystoreProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "com.stastyle.gptwatchbridge"
        minSdk = 31
        targetSdk = 35
        // Version rule: v1.xx.yy, xx = PR number, yy = commit number within the PR.
        // versionCode = xx * 100 + yy.
        versionCode = 106
        versionName = "1.01.06"
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Shizuku: lets this app bind a user service that runs under the shell identity.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
