pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Central rate-limits the ~190 MB Robolectric runtime jar (HTTP 429 seen on run #261),
        // and that refusal fails :app:copyRobolectricRuntime before a single test starts. Google's
        // continuous mirror of Central serves the same bytes, so dependency verification still
        // checks them; only that group is asked of it, and everything else still comes from Central.
        maven("https://maven-central.storage-download.googleapis.com/maven2") {
            content { includeGroup("org.robolectric") }
        }
        mavenCentral()
    }
}
rootProject.name = "StohnWallet"
include(":app")
