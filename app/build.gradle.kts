plugins { id("com.android.application") }

val releaseKeystorePath = System.getenv("HOOKLAB_RELEASE_KEYSTORE")
val releaseKeystorePassword = System.getenv("HOOKLAB_RELEASE_KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("HOOKLAB_RELEASE_KEY_ALIAS") ?: "nzvora-hooklab"
val releaseKeyPassword = System.getenv("HOOKLAB_RELEASE_KEY_PASSWORD") ?: releaseKeystorePassword

android {
    namespace = "dev.nzvora.linkora.extension.hooklab"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.nzvora.linkora.extension.hooklab"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1"
    }
    signingConfigs {
        if (!releaseKeystorePath.isNullOrBlank() && !releaseKeystorePassword.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":contract"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
