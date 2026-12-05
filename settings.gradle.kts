pluginManagement {
    repositories {
        google()
        // The metadata job resolves the plugins from an empty cache over the network, and Kotlin's
        // plugin markers come only from Central and the Gradle Plugin Portal: once the portal's own
        // retries gave up, the compose plugin marker was reported "not found" (the 0.33 release
        // run). Ask Google's mirror of Central for those markers first; Central and the portal stay
        // behind it for the markers only they publish.
        maven("https://maven-central.storage-download.googleapis.com/maven2") {
            content {
                includeGroupByRegex("org\\.jetbrains\\.kotlin.*")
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
