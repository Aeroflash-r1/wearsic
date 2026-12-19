// Wearsic Server — source-level rewrite of the previously jar-only backend.
// Builds against the dependency versions proven in the Termux deployment
// (Ktor 3.6.2, NewPipeExtractor v0.26.5 via JitPack, sqlite-jdbc).
//
// `./gradlew :wearsic-server:installDist` produces
// wearsic-server/build/install/wearsic-server/{bin,lib} — the same shape as
// the existing wearsic-server/{bin,lib} folders, so run-termux.sh keeps
// working unmodified.

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

// Version is owned by ServerVersion.kt (single source of truth). The build
// parses it from source so the JAR name, manifest and /health always agree.
version = {
    val src = file("src/main/kotlin/com/wearsic/server/ServerVersion.kt").readText()
    Regex("VERSION\\s*:\\s*String\\s*=\\s*\"([^\"]+)\"").find(src)
        ?.groupValues?.get(1)
        ?: throw GradleException("Could not parse ServerVersion.VERSION from ServerVersion.kt")
}()

val ktorVersion = "3.6.2"
val coroutinesVersion = "1.10.2"
// 1.12.0 ships Kotlin-2.4 metadata (unreadable by this project's Kotlin
// 2.2.10 toolchain) — it lands with the Kotlin 2.4 migration, not before.
val serializationVersion = "1.11.0"

dependencies {
    // --- Ktor server (CIO engine — matches original deployment) ---
    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-cio-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-host-common-jvm:$ktorVersion")
    // Range handling for file responses (cached transcodes): byte-exact
    // 206s instead of re-transferring the whole song per range request.
    implementation("io.ktor:ktor-server-partial-content-jvm:$ktorVersion")
    // gzip for JSON responses. Over Tailscale Funnel (relayed link, 50-150ms
    // RTT) bytes are the scarce resource: list payloads shrink ~3-5x. An
    // allow-list keeps audio streams out of the compressor — they are already
    // compressed and Range requests must stay byte-exact.
    implementation("io.ktor:ktor-server-compression-jvm:$ktorVersion")
    // Baseline security headers (nosniff / frame-deny / referrer) on every response.
    implementation("io.ktor:ktor-server-default-headers-jvm:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktorVersion")

    // --- Ktor client (CIO engine — used for BOTH NewPipe extraction requests
    //     and the audio proxy, replacing the old raw HttpURLConnection path) ---
    implementation("io.ktor:ktor-client-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-client-cio-jvm:$ktorVersion")
    implementation("io.ktor:ktor-client-content-negotiation-jvm:$ktorVersion")

    // --- Coroutines / serialization ---
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:$coroutinesVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-slf4j:$coroutinesVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:$serializationVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$serializationVersion")
    // Protobuf wire format for the watch's big list payloads (search /
    // related / albums / playlists / recommendations). JSON stays the
    // default everywhere else; see Models.kt field numbers.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:$serializationVersion")

    // --- Extraction ---
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")

    // --- HTTP client ---
    // OkHttp (not java.net.http) is the transport for every server-side HTTP
    // call: Android's android.jar has no java.net.http package, so the same
    // engine module can run embedded in the phone app on ART. 4.12.1 is the
    // exact version already shipped on the phone classpath (Media3 datasource).
    implementation("com.squareup.okhttp3:okhttp:4.12.1")

    // --- Persistence ---
    // Capped at 3.46.1.0: 3.47+ mis-detects Android under a glibc JDK in
    // on-device dev shells (Bionic native then fails with "invalid ELF
    // header"), and 3.53+ drops the Linux-Android (Bionic) natives the
    // Termux deployment needs entirely. 3.51.3.0 was verified working on
    // the Termux JDK itself, but unblock the local test gate first.
    implementation("org.xerial:sqlite-jdbc:3.46.1.0")

    // --- Logging ---
    implementation("ch.qos.logback:logback-classic:1.6.8")

    // --- Tests ---
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.junit.jupiter:junit-jupiter-params:5.10.2")
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    testImplementation("io.ktor:ktor-client-content-negotiation-jvm:$ktorVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
}

application {
    // Matches the com.wearsic.server package used by the previous compiled
    // jar, so nothing about the deployment path changes.
    mainClass.set("com.wearsic.server.ApplicationKt")
}

// Stamp the version into the JAR manifest so a deployed install can be
// identified without source access:
//   unzip -p wearsic-server/lib/wearsic-server-<v>.jar META-INF/MANIFEST.MF
// Configured eagerly (not in doLast), so the configuration cache stays happy.
tasks.jar {
    manifest {
        attributes(
            "Implementation-Title" to "wearsic-server",
            "Implementation-Version" to project.version,
        )
    }
}

// Bytecode target is Java 17 on purpose, and the TOOLCHAIN is intentionally
// NOT pinned anymore.
//
// `jvmToolchain(17)` made a JDK 17 mandatory on every build machine — a phone
// running only openjdk-25, or a CI image with 21, could not build this module
// at all. Bytecode compatibility is what the deployment needs (Java 17 classes
// run on 17, 21 and 25 alike), so that is what is pinned; which JDK does the
// compiling is left to the environment.
//
// -Xjdk-release=17 keeps the other half of the promise: compiling on JDK 25
// must not silently link against a JDK 25 API that an install still on 17 does
// not have.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.test {
    useJUnitPlatform()
    // CI live-smoke cookie: forwarded straight into the forked test JVM so a
    // reused Gradle daemon (whose cached environment may predate the secret)
    // can never hide it. The plain WEARSIC_YOUTUBE_COOKIE env var keeps
    // working for local runs.
    providers.gradleProperty("wearsic.youtube.cookie").orNull
        ?.takeIf { it.isNotBlank() }
        ?.let { environment("WEARSIC_YOUTUBE_COOKIE", it) }
    // Keep test stdout/stderr visible in CI logs: the live smoke prints its
    // cookie state there, and Gradle's default has proven too eager at
    // hiding that output when tests fail.
    testLogging {
        showStandardStreams = true
    }
}
