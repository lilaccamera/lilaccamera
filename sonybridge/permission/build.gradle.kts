plugins {
    alias(libs.plugins.android.application)
}

// Takes the place of the ROM's /system/app/ImageProcessorPermission (same package name) through the bridge's recovery
// zip. No code; signed with the bridge's key (sonybridge/README.md, "Recovery zip"): by the release workflow through
// RELEASE_* properties like :sonybridge, or by hand with apksigner (without them the release APK comes out unsigned).
android {
    namespace = "com.sonymobile.imageprocessor.permission"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.sonymobile.imageprocessor.permission"
        minSdk = 31 // knownSigner
        targetSdk = 36
        // Above the ROM's copy (2752512), so the package never counts as a downgrade.
        versionCode = 2752600
        versionName = "1.5.A.0.0-lilac1"
    }

    signingConfigs {
        create("release") {
            val storeFileProp = project.findProperty("RELEASE_STORE_FILE") as? String
            if (storeFileProp != null) {
                storeFile = rootProject.file(storeFileProp)
                storePassword = project.findProperty("RELEASE_STORE_PASSWORD") as? String
                keyAlias = project.findProperty("RELEASE_KEY_ALIAS") as? String
                keyPassword = project.findProperty("RELEASE_KEY_PASSWORD") as? String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release").takeIf { it.storeFile != null }
        }
    }
    lint { checkReleaseBuilds = false }
}
