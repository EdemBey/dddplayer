pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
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
        mavenCentral()
        // Our build of the libtorrent4j natives, from the releases of the fork (docs/en/native-libs.md).
        // Exclusive: the stock natives of Maven Central read our start block as a real deadline, so they must not resolve at all.
        // -PlibtorrentRepo=<dir or url with the same layout> tries a build that is not released yet
        exclusiveContent {
            forRepository {
                ivy {
                    name = "libtorrent4jFork"
                    url = uri(
                        providers.gradleProperty("libtorrentRepo")
                            .getOrElse("https://github.com/EdemBey/libtorrent4j/releases/download")
                    )
                    patternLayout { artifact("[revision]/[artifact]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModuleByRegex("org\\.libtorrent4j", "libtorrent4j-android-.*") }
        }
    }
}

rootProject.name = "DDD Video Player"
include(":app")

// Нативная конвертация Dolby Vision (AAR в app/libs) собирается отдельно и только по запросу:
// ./gradlew -Pdovi=true :dovi:assembleRelease. Обычной сборке и CI NDK и Rust не нужны
if (providers.gradleProperty("dovi").orNull == "true") {
    include(":dovi")
}
 
