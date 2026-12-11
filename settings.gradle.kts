pluginManagement {
    val reviewMaven = System.getenv("REVIEW_MAVEN_ROOT")
    repositories {
        if (reviewMaven != null) {
            maven {
                url = uri(reviewMaven)
                metadataSources {
                    gradleMetadata()
                    mavenPom()
                    artifact()
                }
            }
        } else {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
    }
}

dependencyResolutionManagement {
    val reviewMaven = System.getenv("REVIEW_MAVEN_ROOT")
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (reviewMaven != null) {
            maven {
                url = uri(reviewMaven)
                metadataSources {
                    gradleMetadata()
                    mavenPom()
                    artifact()
                }
            }
        } else {
            google()
            mavenCentral()
            maven { url = uri("https://jitpack.io") }
        }
    }
}

rootProject.name = "relay-sms"
include(":jvm-core", ":android-core", ":sender", ":receiver")
project(":jvm-core").projectDir = file("core/jvm-core")
project(":android-core").projectDir = file("core/android-core")
project(":sender").projectDir = file("apps/sender")
project(":receiver").projectDir = file("apps/receiver")
