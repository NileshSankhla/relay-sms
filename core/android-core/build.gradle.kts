import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.library")
}

android {
    namespace = "in.relaysms.v2.core"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 34
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    constraints {
        implementation("androidx.fragment:fragment:1.9.2")
        implementation("androidx.activity:activity:1.13.0")
        implementation("androidx.savedstate:savedstate-android:1.5.0")
        implementation("androidx.collection:collection:1.7.0")
        implementation("com.google.firebase:firebase-annotations:18.0.0")
    }
    api(project(":jvm-core"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    api("androidx.core:core-ktx:1.20.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("com.google.firebase:firebase-common:23.0.0")
    implementation("com.google.firebase:firebase-components:20.0.0")
    implementation("com.google.android.gms:play-services-tasks:18.4.1")
    api("net.java.dev.jna:jna:5.19.1@aar")
    api("com.goterl:lazysodium-android:5.2.0") {
        exclude(group = "net.java.dev.jna", module = "jna")
    }

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation(testFixtures(project(":jvm-core")))
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("junit:junit:4.13.2")
}
