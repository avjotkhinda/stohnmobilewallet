pluginManagement {
    repositories {
        google()
        // The metadata job resolves the plugins from an empty cache over the network, and every
        // plugin marker of this build that Google does not serve comes from Central and the Gradle
        // Plugin Portal: the compose marker was reported "not found" once the portal's own retries
        // gave up, and the detekt marker the same way on the next run. Ask Google's mirror of
        // Central for both, so no declared plugin needs the portal; it stays behind Central for any
        // plugin added later that only it publishes.
        maven("https://maven-central.storage-download.googleapis.com/maven2") {
            content {
                includeGroupByRegex("org\\.jetbrains\\.kotlin.*")
                includeGroup("io.gitlab.arturbosch.detekt")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Central rate-limits artifacts this build needs and refuses with HTTP 429: the ~190 MB
        // Robolectric runtime jar (run #261), Kotlin's artifacts and org.ow2.asm (the 0.33 release
        // run). A refusal fails the build before it starts, and naming groups one run at a time only
        // moves the 429 to the next group. Google's continuous mirror of Central serves the same
        // bytes, so dependency verification still checks them; it is asked first for every Central
        // module, and mavenCentral() stays behind it as the fallback for anything the mirror does
        // not have.
        maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()
    }
}
rootProject.name = "StohnWallet"
include(":app")
