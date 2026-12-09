# THIRD_PARTY

Every third-party component used by this project, with its version, its license, what it is used
for and where it comes from. Versions are taken from the real build files (`android/app/build.gradle.kts`,
`android/engine/build.gradle.kts`, `android/engine/fetch-source.sh`, `pc/udreceiver/Cargo.toml`,
`pc/Cargo.lock`) and licenses from a file or a tool output on this machine. "unknown" means no
license text could be read from the cached artifact; it must be resolved before distribution.

**Rule.** Add a row **before** the first use of a component. GPL, LGPL and AGPL components need
the owner's written OK, noted in their row.

## Android app (shipped in the APK)

| Component | Version or commit | License | Used for | Source URL |
|---|---|---|---|---|
| GeckoView (`geckoview-arm64-v8a`) | 159.0.20261102144711 | MPL-2.0 (stated in `assets/omni.ja` → `chrome/toolkit/content/global/license.html` inside the AAR) | the desktop Browser window | https://maven.mozilla.org/maven2/org/mozilla/geckoview/ |
| GeckoView bundled `liblgpllibs.so` | ships inside the same AAR | LGPL (the same `license.html` lists GNU LGPL 2.1 and 3.0) | native library inside the APK and inside `libxul`'s dependencies | https://maven.mozilla.org/maven2/org/mozilla/geckoview/ |
| androidx.media (`androidx.media:media`) | 1.7.0 | unknown | media-session notification (B-136) | https://developer.android.com/jetpack/androidx/releases/media |
| Kotlin standard library (`org.jetbrains.kotlin:kotlin-stdlib`) | 2.2.10 (forced in `android/app/build.gradle.kts`) | unknown | Kotlin runtime | https://github.com/JetBrains/kotlin |
| JUnit (`junit:junit`) | 4.13.2 | EPL-1.0 (`LICENSE-junit.txt` inside the jar) | unit tests only, not shipped | https://github.com/junit-team/junit4 |
| JSON-java (`org.json:json`) | 20240303 | Public Domain (`pom.xml` inside the jar) | unit tests only, not shipped | https://github.com/stleary/JSON-java |

## Android engine (shipped as `libblackbox.so` and dexed Java)

| Component | Version or commit | License | Used for | Source URL |
|---|---|---|---|---|
| Blacks-BlackBox (`Bcore`) | 40282a7bf4500948cfd598fc67e6e63114b26dd9 | Apache-2.0 (`android/engine/vendor/source/LICENSE`) | app virtualization engine (hidden guest apps) | https://github.com/Black00Z/Blacks-BlackBox |
| BlackReflection (`:black-reflection`) and the annotation compiler (`:compiler`) | same commit | Apache-2.0 (the same repository `LICENSE`) | reflection helper; annotation processor at build time | https://github.com/Black00Z/Blacks-BlackBox |
| Dobby | e9fe7fbecae47a2287e761080f8b1133cc22e8fa | Apache-2.0 (`android/engine/vendor/dobby/LICENSE`) | inline hooking in `libdobby.so` | https://github.com/jmpews/Dobby |
| xDL | bundled in `vendor/source/Bcore/src/main/cpp/xdl` (same Blacks-BlackBox commit) | unknown (its notice is stripped from the bundled files; upstream xDL is MIT, to be restored before distribution) | ELF/linker helpers compiled into `libblackbox.so` | https://github.com/hexhacking/xDL |
| FreeReflection (`com.github.tiann:FreeReflection`) | 3.2.2 | unknown | hidden-API access | https://github.com/tiann/FreeReflection |
| toml4j (`com.moandjiezana.toml:toml4j`) | 0.7.2 | MIT (`pom.xml` inside the jar) | TOML parsing | https://github.com/mwanji/toml4j |
| Gson (`com.google.code.gson:gson`) | 2.8.1 (via toml4j) | unknown (the pom inside the 2.8.1 jar has no license block) | JSON for toml4j | https://github.com/google/gson |
| AndroidX appcompat (`androidx.appcompat:appcompat`) | 1.2.0 | unknown | engine UI base | https://developer.android.com/jetpack/androidx/releases/appcompat |
| Material Components (`com.google.android.material:material`) | 1.3.0 | unknown | engine UI widgets | https://github.com/material-components/material-components-android |
| JavaPoet (`com.squareup:javapoet`) | 1.13.0 | Apache-2.0 (`pom.xml` inside the jar) | code generation in `:compiler`, build time only | https://github.com/square/javapoet |
| AutoService (`com.google.auto.service:auto-service`) | 1.1.1 | unknown | service registration in `:compiler`, build time only | https://github.com/google/auto/tree/main/service |

## PC receiver (`pc/udreceiver`, versions from `pc/Cargo.lock`, licenses from `cargo metadata`)

| Component | Version or commit | License | Used for | Source URL |
|---|---|---|---|---|
| rustls | 0.23.46 | Apache-2.0 OR ISC OR MIT | TLS between phone and PC | https://crates.io/crates/rustls |
| ring | 0.17.14 | Apache-2.0 AND ISC | TLS crypto backend | https://crates.io/crates/ring |
| rcgen | 0.14.10 | MIT OR Apache-2.0 | generates the receiver's certificate | https://crates.io/crates/rcgen |
| jpeg-encoder | 0.6.1 | (MIT OR Apache-2.0) AND IJG | encodes webcam frames sent to the phone | https://crates.io/crates/jpeg-encoder |
| windows | 0.62.2 | MIT OR Apache-2.0 | Win32 API: window, input, D3D11, Media Foundation, WASAPI, WinUSB | https://crates.io/crates/windows |

## Build tools (not shipped)

| Component | Version or commit | License | Used for | Source URL |
|---|---|---|---|---|
| Android Gradle Plugin | 9.4.1 (`android/build.gradle.kts`) | unknown | builds the Android app and engine | https://developer.android.com/build/releases/gradle-plugin |
| Gradle | 9.8.1 (`android/gradlew`) | unknown | build runner | https://gradle.org |
| Android SDK platform | android-37.2 (compileSdk 37, `android/app/build.gradle.kts`) | unknown | compile against the platform | https://developer.android.com/studio |
| Android NDK | 26.1.10909125 (`android/engine/build.gradle.kts`) | unknown | compiles `libblackbox.so` and `libdobby.so` | https://developer.android.com/ndk |
| CMake | not pinned (AGP default from the SDK) | unknown | engine native build | https://cmake.org |
| Rust toolchain | rustc 1.99.1, cargo 1.99.1 (this machine) | unknown | builds the PC receiver | https://www.rust-lang.org |

## Transitive dependencies

Commands used on 2026-12-09:

- `./gradlew :app:dependencies --configuration debugRuntimeClasspath` (from `android/`), which
  resolved the app's whole runtime classpath (the largest groups: `androidx.*`, Kotlin stdlib
  2.2.10, `com.google.android.material`, `org.mozilla.geckoview`, `com.moandjiezana.toml`,
  `com.github.tiann:FreeReflection`, `androidx.media3` 1.11.1 via GeckoView);
- `cargo tree` and `cargo metadata --format-version 1` (from `pc/`), 78 packages in the receiver's
  tree.

**GPL, LGPL and AGPL check:** none found among the Maven/Gradle or the Rust dependencies.

Two items are flagged, both from GeckoView:

1. **GeckoView itself is MPL-2.0.** That is a file-level copyleft license: if we modify GeckoView
   source, the modified files must be published. We ship the AAR unmodified. Its source is
   published at https://hg.mozilla.org/releases/mozilla-release.
2. **GeckoView bundles `liblgpllibs.so`, which is LGPL** (`lib/arm64-v8a/liblgpllibs.so`
   inside the universal and arm64 APKs: GeckoView ships for arm64-v8a only, so the x86_64 APK
   does not carry it; the license text inside `assets/omni.ja` lists GNU LGPL 2.1
   and 3.0). LGPL is not covered by the owner's written OK yet: **this row needs the owner's
   decision, and the APK must let a user relink/replace that library before distribution**
   (an LGPL requirement). Reported to the owner on 2026-12-09; not resolved here.

### Licences screen check

`android/app/src/main/java/dev/unifieddesktop/app/HomeActivity.kt` shows GeckoView (MPL-2.0);
"Blacks-BlackBox, Dobby, AndroidX, Material Components, Gson and the Kotlin standard library"
(Apache-2.0); and "xDL, FreeReflection and toml4j" (MIT).

Components compiled into the APK that the screen does not name:

- `androidx.media3` (ExoPlayer) 1.11.1, pulled in by GeckoView; arguably covered by the generic
  word "AndroidX", but it is a separate library family.
- `kotlinx-coroutines-core` 1.9.0, pulled in by `androidx.lifecycle`; not the Kotlin standard
  library and not named.
- `org.jetbrains:annotations` 23.0.0 and `org.jspecify:jspecify` 1.0.0 (annotations only), not
  named.

The screen also states the licenses of four components whose license could not be read from the
cached artifacts (see the "unknown" rows above); the screen text and this file must be made to
agree before a release.
