plugins {
    alias(libs.plugins.android.application)
}

// Takes the place of the ROM's /system/app/ImageProcessorPermission (same package name) through the bridge's recovery
// zip. No code; release builds come out unsigned and are signed with the bridge's key (sonybridge/README.md, "Recovery zip").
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

    buildTypes {
        release { isMinifyEnabled = false }
    }
    lint { checkReleaseBuilds = false }
}
