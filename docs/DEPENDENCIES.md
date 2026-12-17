# Pinned Dependencies, Licenses, and Offline Reproducible Builds

Every build, test, and verification dependency in Relay SMS v2 is pinned to an exact version, constrained in `gradle/verification-metadata.xml` (**664** SHA-256 verified components under `<verify-metadata>true</verify-metadata>`), and verified against local Gradle / npm caches.

## 1. JVM Core (`core/jvm-core/build.gradle`)

Runtime (`implementation`) contains **zero** native libraries or desktop JNA jars; libsodium (`lazysodium-java`) is isolated to `testImplementation` behind `relay.Crypto`. Shared `MemoryRelay` lives in `java-test-fixtures` (`core/jvm-core/src/testFixtures/`) and never ships in production JARs/APKs.

| Scope | Coordinate | Version | Verified License |
| --- | --- | --- | --- |
| Build plugin | `org.jetbrains.kotlin:kotlin-gradle-plugin` | `2.4.20` | Apache-2.0 |
| Classpath constraint | `com.google.errorprone:error_prone_annotations` | `2.48.0` | Apache-2.0 |
| Main (`implementation`) | `org.jetbrains.kotlin:kotlin-stdlib` | `2.4.20` | Apache-2.0 |
| Main (`implementation`) | `com.google.code.gson:gson` | `2.11.0` | Apache-2.0 |
| Test (`testImplementation`) | `com.goterl:lazysodium-java` | `5.2.0` | MPL-2.0 |
| Test (`testImplementation`) | `net.java.dev.jna:jna` | `5.17.0` | LGPL-2.1-or-later OR Apache-2.0 |
| Test (`testImplementation`) | `junit:junit` | `4.13.2` | EPL-1.0 |
| Test (`testRuntimeOnly`) | `org.hamcrest:hamcrest-core` | `1.3` | BSD-3-Clause |

## 2. Android Modules (`core/android-core/`, `apps/relay/`)

- **Shared library (`:android-core`)**: `com.android.library` `9.4.1`, `minSdk 34`, `compileSdk 36`, `JvmTarget.JVM_21`, `androidx.core:core-ktx:1.18.0` (Apache-2.0), `androidx.lifecycle:lifecycle-runtime-ktx:2.10.0` (Apache-2.0), `com.google.firebase:firebase-common:23.0.0`, `com.google.firebase:firebase-components:20.0.0`, `com.google.android.gms:play-services-tasks:18.4.0`, `com.goterl:lazysodium-android:5.2.0` (MPL-2.0), `net.java.dev.jna:jna:5.17.0@aar` (LGPL-2.1/Apache-2.0).
- **Unified app (`:relay`, `in.relaysms.v2`, `apps/relay/build.gradle.kts`)**: Built directly on upstream `FossifyOrg/Messages` `1.10.3` (`875091379bae363284cd7db02a1d5a361c11486c`, GPL-3.0-or-later) using Fossify Commons `SimpleActivity` XML + AndroidX ViewBinding + Room + EventBus (`com.android.application` `9.4.1`, `minSdk 34`, `targetSdk 36`, `compileSdk 37.2`, `JvmTarget.JVM_21`, `org.jetbrains.kotlin.plugin.serialization:2.4.20`, `com.google.devtools.ksp:2.3.12`), integrating all Relay SMS setup/pairing/forwarding/receiving controls inside the three-dot **`Relay SMS`** menu (`Sender`, `Receiver`, and `Both`) and replacing upstream `AboutActivity` with a custom GPL-3.0 `RelayAboutActivity`:
  - Fossify & AndroidX messaging/UI libraries: `org.fossify:commons:7.1.3` (GPL-3.0-or-later; `AboutActivity`, `ContributorsActivity`, `FAQActivity`, `LicenseActivity`, and `DonationActivity` removed via `tools:node="remove"`), `org.fossify:mmslib:1.0.1` (Apache-2.0), `org.fossify:IndicatorFastScroll:4524cd0b61` (Apache-2.0), `org.greenrobot:eventbus:3.3.1` (Apache-2.0), `androidx.room:{room-runtime,room-ktx,room-compiler}:2.8.5` (Apache-2.0, KSP), `androidx.swiperefreshlayout:swiperefreshlayout:1.2.0`, `androidx.constraintlayout:constraintlayout:2.2.2`, `androidx.documentfile:documentfile:1.1.0`, `androidx.lifecycle:lifecycle-process:2.10.0`, `com.googlecode.ez-vcard:ez-vcard:0.12.2` (BSD-2-Clause), and `org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0` (Apache-2.0).
  - Relay v2 runtime, background delivery, FCM, and QR pairing libraries: `androidx.activity:activity-ktx:1.13.0`, `androidx.lifecycle:lifecycle-runtime-ktx:2.10.0`, `androidx.work:work-runtime-ktx:2.12.0`, `com.google.firebase:firebase-messaging:26.0.2`, `androidx.camera:{camera-core,camera-camera2,camera-lifecycle,camera-view}:1.4.2`, and `com.google.zxing:core:3.5.3` (all Apache-2.0), plus `androidx.compose:compose-bom:2026.11.01` platform and `savedstate`/`collection` constraints aligning `:relay` compile and runtime versions with `:android-core`.

### Offline Reproducible Gradle Build & Strict Verification

1. Ensure Gradle `9.8.2`, JDK `21+`, and Android SDK platforms `android-36` + `android-37.2` (`build-tools;36.0.0`) are installed.
2. Create `local.properties` (gitignored) with `sdk.dir=/path/to/Android/Sdk`.
3. Public instance and Firebase options are supplied dynamically at first run (no `google-services.json` required at build time).
4. All **664** Gradle artifact SHA-256 checksums live in `gradle/verification-metadata.xml` (`<verify-metadata>true</verify-metadata>`).

## 3. Relay & SQL Test Suite (`package.json` + `package-lock.json`)

| Scope | Package | Version | Verified License |
| --- | --- | --- | --- |
| Edge (`dependencies`) | `jose` | `6.2.19` | MIT |
| Edge (`dependencies`) | `zod` | `4.6.7` | MIT |
| Single-session DB test (`devDependencies`) | `@electric-sql/pglite` | `0.6.3` | Apache-2.0 |

## 4. Admin Panel (`admin/package.json` + `admin/package-lock.json`)

- **Runtime dependencies**: none (`0` third-party runtime packages, zero CDN/font links).
- **Dev/Build dependencies (pinned exact, `lockfileVersion: 3`)**: `typescript@6.0.3` (`Apache-2.0`), `esbuild@0.28.2` (`MIT`).

## 5. Reference Vector Cross-Check (`tools/reference_vectors.py`)

Uses Python 3 stdlib + `libsodium` C (`linux64/libsodium.so` extracted from cached `lazysodium-java-5.2.0.jar`).
