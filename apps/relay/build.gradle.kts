import java.io.File
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

apply(from = rootProject.file("gradle/versioning.gradle.kts"))

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.isFile) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseSigning = keystorePropsFile.isFile &&
    !keystoreProps.getProperty("storeFile").isNullOrBlank() &&
    !keystoreProps.getProperty("storePassword").isNullOrBlank() &&
    !keystoreProps.getProperty("keyAlias").isNullOrBlank() &&
    !keystoreProps.getProperty("keyPassword").isNullOrBlank()

android {
    namespace = "org.fossify.messages"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                val sf = keystoreProps.getProperty("storeFile")
                storeFile = File(sf).let { if (it.isAbsolute) it else rootProject.file(sf) }
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "in.relaysms.v2"
        minSdk = 34
        targetSdk = 36
        versionCode = project.extra["relayVersionCode"] as Int
        versionName = project.extra["relayVersionName"] as String
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("r8Verify") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            proguardFile(rootProject.file("core/android-core/proguard-r8verify.pro"))
            testProguardFile(rootProject.file("core/android-core/proguard-r8verify.pro"))
            matchingFallbacks += listOf("release")
        }
    }

    dependenciesInfo {
        includeInApk = false
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        lintConfig = file("lint.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
    }

    if (providers.gradleProperty("r8Test").orNull == "true") {
        testBuildType = "r8Verify"
    }

    sourceSets {
        // Test-only probe activities included strictly in debug/r8Verify, never in release.
        getByName("debug") {
            kotlin.directories.add("src/probe/kotlin")
            manifest.srcFile("src/probe/AndroidManifest.xml")
        }
        getByName("r8Verify") {
            kotlin.directories.add("src/probe/kotlin")
            manifest.srcFile("src/probe/AndroidManifest.xml")
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    constraints {
        implementation("androidx.savedstate:savedstate:1.5.0")
        implementation("androidx.savedstate:savedstate-android:1.5.0")
        implementation("androidx.savedstate:savedstate-ktx:1.5.0")
        implementation("androidx.collection:collection:1.7.0")
    }
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation(project(":android-core"))

    // Pinned upstream FossifyOrg/Messages v1.10.3 dependencies
    implementation("org.fossify:commons:7.1.3")
    implementation("org.greenrobot:eventbus:3.3.1")
    implementation("org.fossify:IndicatorFastScroll:4524cd0b61")
    implementation("org.fossify:mmslib:1.0.1")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")
    implementation("com.googlecode.ez-vcard:ez-vcard:0.12.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // Relay v2 runtime, background delivery, FCM, and QR pairing dependencies
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.google.firebase:firebase-messaging:26.0.3")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.zxing:core:3.5.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation(testFixtures(project(":jvm-core")))

    add("r8VerifyImplementation", "androidx.tracing:tracing:1.2.0")
    androidTestImplementation(testFixtures(project(":jvm-core")))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
