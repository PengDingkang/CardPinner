import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing comes from MIPAY_RELEASE_* or RELEASE_* environment variables
// (injected by a local signing script or CI), or from release* Gradle/local.properties keys.
// Environment values win. Without all four the release APK stays unsigned.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}

fun releaseSigningValue(localName: String, vararg environmentNames: String): String? =
    environmentNames.firstNotNullOfOrNull { name ->
        providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }
    }
        ?: providers.gradleProperty(localName).orNull?.takeIf { it.isNotBlank() }
        ?: localProperties.getProperty(localName)?.takeIf { it.isNotBlank() }

val releaseStoreFile = releaseSigningValue("releaseStoreFile", "MIPAY_RELEASE_STORE_FILE", "RELEASE_STORE_FILE")
val releaseStorePassword = releaseSigningValue("releaseStorePassword", "MIPAY_RELEASE_STORE_PASSWORD", "RELEASE_STORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("releaseKeyAlias", "MIPAY_RELEASE_KEY_ALIAS", "RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("releaseKeyPassword", "MIPAY_RELEASE_KEY_PASSWORD", "RELEASE_KEY_PASSWORD")
val hasReleaseSigning = listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
    .all { it != null }

android {
    namespace = "org.hdhmc.cardpinner"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.hdhmc.cardpinner"
        minSdk = 29
        targetSdk = 37
        versionCode = providers.gradleProperty("appVersionCode").get().toInt()
        versionName = providers.gradleProperty("appVersionName").get()
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // minSdk 29: v1 (JAR) is never needed, and the build emits a v3 block only,
                // which every API 28+ device verifies. v3 also keeps key rotation available.
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // The module only runs inside the 64-bit tsmclient process on arm64 devices.
            ndk {
                abiFilters += "arm64-v8a"
            }
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    packaging {
        resources {
            merges += "META-INF/xposed/*"
        }
    }

    lint {
        // Release ships arm64-v8a only on purpose; ChromeOS is not a target.
        disable += "ChromeOsAbiSupport"
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("org.luckypray:dexkit:2.3.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
