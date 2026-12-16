import java.io.File
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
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
    namespace = "in.relaysms.v2"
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
        compose = true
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
        // Test-only probe activity included strictly in debug/r8Verify, never in release.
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

dependencies {
    implementation(project(":android-core"))
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-service:2.10.0")
    implementation("androidx.fragment:fragment:1.9.1")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.google.firebase:firebase-messaging:26.0.2")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.fossify:mmslib:1.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation(testFixtures(project(":jvm-core")))

    add("r8VerifyImplementation", "androidx.tracing:tracing:1.2.0")
    add("r8VerifyImplementation", "androidx.compose.ui:ui-test-manifest")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.11.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(testFixtures(project(":jvm-core")))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
