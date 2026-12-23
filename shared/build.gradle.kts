// Shared Android library used by the watch app (:app).
//
// Holds ONLY platform-independent pieces with identical package names to
// their original locations (com.wearsic.app.*), so existing call sites in
// the watch app compile unchanged:
//   - domain models + error hierarchy      (model/)
//   - wire DTOs                            (network/model/)
//   - OkHttp transport + API client        (network/, network/model/)
//   - URL policy + input validation        (util/)
//   - at-rest secret encryption            (data/SecretBox)
//
// Anything Wear-specific (Tiles, Rotary, Health, watch lifecycle) stays in
// :app. If a piece needs watch-only types, it does not belong here.
plugins {
  // AGP 9 carries Kotlin itself (same reason :app never applies
  // kotlin-android) — adding it again is a duplicate-extension error.
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.serialization)
}

android {
  namespace = "com.wearsic.shared"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    minSdk = 26
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  // Same toolchain rationale as :app (Robolectric SDK-36 needs JDK 21+).
  java {
    toolchain {
      languageVersion = JavaLanguageVersion.of(21)
    }
  }
}

dependencies {
  implementation(libs.okhttp)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.serialization.protobuf)
  implementation(libs.serialization.core)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)

  testImplementation(libs.junit)
}
