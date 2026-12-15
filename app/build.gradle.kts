import com.android.build.gradle.AppExtension
import com.android.build.gradle.internal.api.BaseVariantOutputImpl
// Alias, not plain java.io.File: inside the task blocks
// below, Gradle's `java` extension shadows the java
// package, so java.io.File fails to resolve (CI #16).
import java.io.File as IoFile
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use(::load)
    }
}

// Single source for the version shown in the app AND in
// the APK file name (Ambri's Download folder filled with
// muse-multi-debug-apk (2)-(10).zip, all identical names).
val appVersionName = "1.4.1-bos"
val versionedApkName = "muse-multi-$appVersionName.apk"

android {
    namespace = "com.museai.container"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.museai.container"
        minSdk = 26
        targetSdk = 34
        versionCode = 15
        versionName = appVersionName
    }

    signingConfigs {
        // Fixed debug keystore (keystore/debug.p12) so every GitHub
        // Actions build signs with the SAME key and installs as an
        // update over the previous APK. Without this, each runner
        // generates a fresh debug key and Android refuses the update.
        // AGP already creates a "debug" SigningConfig, so configure
        // it with getByName instead of create.
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.p12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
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
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    testImplementation("junit:junit:4.13.2")
}

// 1.4.1-bos: the APK file itself carries the version
// (muse-multi-1.4.1-bos.apk) instead of app-debug.apk, so
// extracted builds in Ambri's Download folder are
// distinguishable. Signing and applicationId are
// untouched (versionCode 14 -> 15), so install-over
// keeps working.
//
// Workflow caveat (honest): .github/workflows/android.yml
// still uploads the hardcoded path
// app/build/outputs/apk/debug/app-debug.apk under artifact
// name muse-multi-debug-apk, so the artifact zip contains
// app-debug.apk — not the versioned name. The versioned
// APK only sits beside it in the build output. Until the
// workflow path is changed, assembleDebug below also
// writes the identical bytes as app-debug.apk so the
// existing workflow keeps uploading instead of finding
// no file.
// AGP 8.7.3: the new Variant API's VariantOutput has
// no outputFileName (CI Run #16: Unresolved reference),
// so renaming still goes through the legacy variant API,
// which is deprecated but present in AGP 8.x. It is gone
// under AGP 9 / android.newDsl, so this block must be
// revisited on that upgrade. The legacy output type does
// not expose outputFileName on its interface either; the
// setter lives on BaseVariantOutputImpl, hence the cast.
// The `android` accessor is typed as the new DSL
// interface, which has no applicationVariants, so cast
// to the legacy AppExtension that still provides it.
(android as AppExtension).applicationVariants.all {
    val variant = this
    // QC1 minor: debug variant only — a release build
    // must not silently inherit the debug APK name.
    if (variant.buildType.name == "debug") {
        variant.outputs.all {
            val output = this as BaseVariantOutputImpl
            output.outputFileName = versionedApkName
        }
    }
}

// QC4 minor: ONE owner for app-debug.apk. Previously a
// separate copyDebugApkToLegacyName task and
// assembleDebug both declared/wrote the same legacy APK
// (overlapping outputs). The copy task is gone;
// assembleDebug alone declares app-debug.apk as its
// output and copies the versioned APK onto it in
// doLast. The workflow runs assembleDebug, so the zip
// still honestly contains app-debug.apk (identical
// bytes to muse-multi-1.4.1-bos.apk beside it locally).
//
// CI Run #17: NOT tasks.named("assembleDebug") — named()
// looks the task up immediately and throws
// UnknownTaskException because AGP 8.7.3 only creates
// assembleDebug after this script is evaluated.
// matching{}.configureEach{} is lazy instead: the
// predicate is a live filter, so it also catches the
// task AGP registers later, and the configuration
// action runs when assembleDebug is realized — before
// the execution graph/up-to-date check, so the
// inputs/outputs/doFirst/doLast below are registered
// in time, exactly as with named(). assembleDebug is
// a lifecycle task, so its actions run after its
// dependencies (packageDebug) have produced the
// versioned APK the doLast copies.
tasks.matching { it.name == "assembleDebug" }
    .configureEach {
    val debugApkDir = layout.buildDirectory
        .dir("outputs/apk/debug").get().asFile
    // QC2 minor: the doLast copy is part of this task's
    // contract. Declaring the versioned APK as input and
    // app-debug.apk as this task's only legacy output
    // means a missing legacy APK (or a rebuilt versioned
    // APK) makes assembleDebug out-of-date and reruns
    // the copy — an UP-TO-DATE assemble can no longer
    // skip it and leave the workflow with no
    // app-debug.apk to upload. doFirst deletes any stale
    // legacy APK, so a failed assemble leaves none.
    inputs.file(
        layout.buildDirectory.file(
            "outputs/apk/debug/$versionedApkName"
        )
    )
    outputs.file(
        layout.buildDirectory.file(
            "outputs/apk/debug/app-debug.apk"
        )
    )
    doFirst {
        IoFile(debugApkDir, "app-debug.apk").delete()
    }
    doLast {
        val versioned = IoFile(debugApkDir, versionedApkName)
        if (!versioned.exists()) {
            throw GradleException(
                "assembleDebug: $versionedApkName missing; " +
                    "refusing to finish without app-debug.apk"
            )
        }
        versioned.copyTo(
            IoFile(debugApkDir, "app-debug.apk"),
            overwrite = true
        )
    }
}
