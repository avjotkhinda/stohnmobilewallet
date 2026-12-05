pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Central rate-limits the ~190 MB Robolectric runtime jar (HTTP 429 seen on run #261) and
        // Kotlin's artifacts (HTTP 429 seen on the 0.33 release run), and either refusal fails the
        // build before it starts. Google's continuous mirror of Central serves the same bytes, so
        // dependency verification still checks them; only those groups are asked of it, and
        // everything else still comes from Central, which stays the fallback for them too.
        maven("https://maven-central.storage-download.googleapis.com/maven2") {
            content {
                includeGroup("org.robolectric")
                includeGroupByRegex("org\\.jetbrains\\.kotlin.*")
            }
        }
        mavenCentral()
    }
}
rootProject.name = "StohnWallet"
include(":app")
