plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.gitlab.arturbosch.detekt")
    jacoco
}

val releaseStoreFile = System.getenv("STOHN_RELEASE_STORE_FILE")
val releaseStorePassword = System.getenv("STOHN_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = System.getenv("STOHN_RELEASE_KEY_ALIAS")
val releaseKeyPassword = System.getenv("STOHN_RELEASE_KEY_PASSWORD")

val signingReady =
    !releaseStoreFile.isNullOrBlank() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank()

// The versionCode is how many commits are reachable from HEAD: it rises with every commit, so a
// release needs no hand-edited bump, and two builds of the same commit get the same number.
// scripts/release-preflight.sh and scripts/generate-sbom.sh read it the same way, and the preflight
// refuses a literal versionCode here, so this stays the only copy.
val shallowCheckout =
    providers.exec {
        commandLine("git", "rev-parse", "--is-shallow-repository")
    }.standardOutput.asText.get().trim()

check(shallowCheckout == "false") {
    "This checkout is shallow, so the commit count is not the versionCode: check out with " +
        "actions/checkout's fetch-depth: 0, or run `git fetch --unshallow`."
}

val gitVersionCode =
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
    }.standardOutput.asText.get().trim().toInt()

android {
    namespace = "org.stohncoin.wallet"
    compileSdk = 37
    compileSdkMinor = 1

    signingConfigs {
        create("release") {
            if (signingReady) {
                storeFile = file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    defaultConfig {
        applicationId = "org.stohncoin.wallet"
        minSdk = 26
        targetSdk = 36
        versionCode = gitVersionCode
        versionName = "0.33"
        buildConfigField(
            "String",
            "PLAY_INTEGRITY_VERIFICATION_URL",
            "\"${(project.findProperty("stohn.playIntegrityVerificationUrl") as? String)
                ?: System.getenv("STOHN_PLAY_INTEGRITY_VERIFICATION_URL")
                ?: ""}\""
        )
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        compose = true
        // APP_VERSION is read from BuildConfig so that versionName above is the only copy of the
        // version number; AGP stopped generating BuildConfig by default in 8.0.
        buildConfig = true
    }

    testOptions {
        // Robolectric needs the merged manifest and compiled resources to build a simulated
        // device; without this it runs against a stub with no theme, no resources and no manifest.
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }
}

// AGP's *LintChecksClasspath configurations depend on project ':app' itself. Under Gradle 9.9.3 the
// self-dependency is ambiguous: the app's variants do not declare the distinguishing attributes, so
// a plain resolution cannot pick one (this is what made :app:debugAndroidTestLintChecksClasspath
// fail the metadata walk). Pin the artifact type AGP's lint tasks actually consume, so the
// configuration resolves to the classes jar instead of failing variant selection. The init script
// that walks every configuration is intentionally left untouched.
// Applied both up front (for configs that already exist) and again after evaluation, because AGP
// creates some lint classpaths late and may reset their attributes during its own configuration.
fun org.gradle.api.artifacts.Configuration.pinLintArtifactType() {
    attributes.attribute(
        org.gradle.api.attributes.Attribute.of("artifactType", String::class.java),
        "android-classes-jar"
    )
}
configurations.all {
    if (name.endsWith("LintChecksClasspath") || name.endsWith("RuntimeClasspath")) {
        pinLintArtifactType()
    }
}
afterEvaluate {
    listOf(
        "debugLintChecksClasspath",
        "debugAndroidTestLintChecksClasspath",
        "debugUnitTestLintChecksClasspath",
        "releaseLintChecksClasspath"
    ).forEach { name ->
        configurations.findByName(name)?.pinLintArtifactType()
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
    parallel = true
    source.setFrom(files("src/main/java", "src/test/java"))
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "17"
    reports {
        html.required.set(true)
        sarif.required.set(true)
    }
}

// ---- Unit-test coverage -------------------------------------------------------------------
// JaCoCo over the debug unit tests. The Android plugin wires coverage for instrumented tests
// only, so the report and the verification task are declared here and scoped to the two
// packages whose behaviour holds the wallet together.
jacoco { toolVersion = "0.8.12" }

tasks.withType<Test>().configureEach {
    extensions.configure<org.gradle.testing.jacoco.plugins.JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}

// ---- Robolectric runtime ------------------------------------------------------------------
// Robolectric otherwise downloads its android-all runtime jar from Maven Central at test time
// through a bare HttpURLConnection, outside Gradle's repository retries and its caches. One
// failed fetch there kills every Robolectric class at initialization with a
// MavenArtifactFetcher/IOException and reds the unit-test job without a single test running.
// Resolving the same jar as a dependency gives it the retry and caching every other artifact
// already gets, and dependency verification finally covers its bytes.
val robolectricRuntime by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    // Must stay the runtime for sdk=35 in src/test/resources/robolectric.properties: Robolectric
    // maps API 35 to this exact artifact, and an offline run looks for its file name there.
    robolectricRuntime("org.robolectric:android-all-instrumented:15-robolectric-14663667-2-i7")
}

val robolectricRuntimeDir = layout.buildDirectory.dir("robolectric-runtime")

// Robolectric's runtime jar is ~190 MB and Maven Central (and its mirror) answer a cold fetch
// with HTTP 429 often enough that a single attempt is not reliable. Gradle's in-process retry
// does not cover a 429, and the Copy task below would otherwise fail on the first refusal, so
// this task retries the whole resolve-and-copy up to five times with backoff. Each attempt
// re-resolves the configuration, which re-attempts the download instead of reusing a cached
// failure.
abstract class CopyRobolectricRuntimeTask : DefaultTask() {
    @get:Input
    abstract val dependencyCoordinate: Property<String>

    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    @TaskAction
    fun run() {
        val dest = destinationDir.get().asFile
        var lastError: Throwable? = null
        for (attempt in 1..5) {
            try {
                dest.deleteRecursively()
                dest.mkdirs()
                // A fresh detached configuration per attempt: Gradle caches a failed resolution
                // on a single configuration instance, so reusing robolectricRuntime would just
                // re-throw the cached 429. Detached configs also go through dependency
                // verification, so the jar's bytes stay covered.
                val config = project.configurations.detachedConfiguration(
                    project.dependencies.create(dependencyCoordinate.get())
                )
                config.isTransitive = true
                config.resolve().forEach { jar ->
                    if (jar.isFile) jar.copyTo(File(dest, jar.name), overwrite = true)
                }
                if (dest.listFiles()?.none { it.isFile && it.name.endsWith(".jar") } == true) {
                    throw IllegalStateException("no jar produced by $dependencyCoordinate")
                }
                return
            } catch (error: Throwable) {
                lastError = error
                if (attempt < 5) {
                    val backoff = (1L shl (attempt - 1)) * 1000L
                    logger.warn("copyRobolectricRuntime: attempt $attempt of 5 failed ($error); retrying in ${backoff}ms")
                    Thread.sleep(backoff.coerceAtMost(30_000L))
                }
            }
        }
        throw (lastError ?: IllegalStateException("copyRobolectricRuntime failed without an error"))
    }
}

val copyRobolectricRuntime by tasks.registering(CopyRobolectricRuntimeTask::class) {
    dependencyCoordinate.set("org.robolectric:android-all-instrumented:15-robolectric-14663667-2-i7")
    destinationDir.set(robolectricRuntimeDir)
}

tasks.withType<Test>().configureEach {
    dependsOn(copyRobolectricRuntime)
    // No runtime download: the jar is already unpacked under the name Robolectric asks for.
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricRuntimeDir.get().asFile.absolutePath)
    // The backup heap footprint test only makes sense in its own 128 MiB JVM below; the ordinary
    // unit-test tasks must not run it with the full test-worker heap.
    if (name != "backupHeapFootprintTest") {
        exclude("**/BackupHeapFootprintTest.class")
    }
}

val backupHeapFootprintTest = tasks.register<Test>("backupHeapFootprintTest") {
    group = "verification"
    description = "Runs v3 backup export, verification and restore in a 128 MiB JVM and records peak heap and time."
    maxHeapSize = "128m"
    // A fixed 128 MiB SerialGC heap keeps the 64 MiB allocation deterministic: G1 can fail a
    // humongous allocation at random when its regions are fragmented under this heap size.
    minHeapSize = "128m"
    // A small young generation collects short-lived garbage often, so the sampled peak is close
    // to the live baseline plus the 64 MiB array; the rest of the heap is tenured space for it.
    jvmArgs("-XX:+UseSerialGC", "-XX:NewSize=12m", "-XX:MaxNewSize=12m")
    // Clear soft references on every explicit collection so the measured baseline holds only live
    // data and the heap readings do not vary with when the JVM decides to clear them.
    jvmArgs("-XX:SoftRefLRUPolicyMSPerMB=0")
    filter { includeTestsMatching("org.stohncoin.wallet.wallet.BackupHeapFootprintTest") }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}

afterEvaluate {
    val unitTests = tasks.named<Test>("testDebugUnitTest").get()
    backupHeapFootprintTest.configure {
        dependsOn(
            "compileDebugUnitTestKotlin",
            "generateDebugUnitTestConfig",
            "packageDebugUnitTestForUnitTest",
            "bundleDebugClassesToRuntimeJar"
        )
        testClassesDirs = unitTests.testClassesDirs
        classpath = unitTests.classpath
    }
}

val coveragePackages = listOf("wallet", "security")

fun coverageClasses(): FileCollection =
    // AGP 9's built-in Kotlin compiler reports its output under built_in_kotlinc rather than
    // the tmp/kotlin-classes directory older setups use; the javac tree is listed too so any
    // Java sources added later are measured rather than silently skipped.
    files(
        layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
        layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")
    ).asFileTree.matching {
        coveragePackages.forEach { include("org/stohncoin/wallet/$it/**") }
        exclude("**/R.class", "**/R\$*.class", "**/BuildConfig.class", "**/PlayIntegrityClient.class")
    }

val jacocoDebugUnitTestReport =
    tasks.register<org.gradle.testing.jacoco.tasks.JacocoReport>("jacocoDebugUnitTestReport") {
        dependsOn("testDebugUnitTest")
        classDirectories.setFrom(coverageClasses())
        sourceDirectories.setFrom(files("src/main/java"))
        executionData.setFrom(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))
        reports {
            xml.required.set(true)
            html.required.set(true)
        }
    }

tasks.register<org.gradle.testing.jacoco.tasks.JacocoCoverageVerification>(
    "jacocoDebugUnitTestCoverage"
) {
    group = "verification"
    description = "Fails when wallet/ or security/ coverage drops below its floor."
    dependsOn(jacocoDebugUnitTestReport)
    classDirectories.setFrom(coverageClasses())
    sourceDirectories.setFrom(files("src/main/java"))
    executionData.setFrom(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))
    // The floors are a ratchet, not a target: they sit just under what the suites measure
    // today (wallet 98.1%, security 82.8% instruction) so the number can only go up. A new
    // untested class in either package trips this; a refactor of covered code does not.
    violationRules {
        isFailOnViolation = true
        rule {
            element = "PACKAGE"
            includes = listOf("org.stohncoin.wallet.wallet")
            limit {
                counter = "INSTRUCTION"
                value = "COVEREDRATIO"
                minimum = "0.95".toBigDecimal()
            }
        }
        rule {
            element = "PACKAGE"
            includes = listOf("org.stohncoin.wallet.security")
            limit {
                counter = "INSTRUCTION"
                value = "COVEREDRATIO"
                minimum = "0.75".toBigDecimal()
            }
        }
    }
}

// Fail fast when a release task runs without the four STOHN_RELEASE_* variables set;
// an unsigned release APK must never silently leave the CI/build machine.
gradle.taskGraph.whenReady {
    val hasReleaseTask = allTasks.any { it.name.endsWith("Release") }
    if (hasReleaseTask) {
        require(signingReady) {
            "Release signing requires STOHN_RELEASE_STORE_FILE, STOHN_RELEASE_STORE_PASSWORD, " +
                "STOHN_RELEASE_KEY_ALIAS and STOHN_RELEASE_KEY_PASSWORD to be set. " +
                "Refusing to produce an unsigned release build."
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("androidx.biometric:biometric:1.4.0-rc01")
    implementation("com.google.android.play:integrity:1.7.0")
    // Deprecated in 1.1.0 with no replacement class: the final release, not a version to bump.
    // AppAuthManager records why the migration cannot be a drive-by.
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("org.tukaani:xz:1.12")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    // Unit tests run against the mockable android.jar, whose org.json throws "not mocked" on
    // every call. WalletRpc speaks JSON-RPC, so its tests need a real implementation on the
    // test classpath; this is the reference org.json that Android's own copy derives from.
    testImplementation("org.json:json:20240303")
    // Robolectric runs the app's Android code paths on the JVM against a simulated framework, so
    // the parts that only make sense with a real Context - the app-lock store, Compose screens -
    // can be exercised by the same `test` task as everything else. Pinned to API 35 in
    // src/test/resources/robolectric.properties because CI runs JDK 17 and API 36 needs JDK 21.
    // Its android-all runtime is a real dependency resolved above, not a test-time download, so
    // a flaky fetch cannot fail the class initializers before the tests start.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.11.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.11.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}
