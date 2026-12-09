pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        mavenLocal {
            content {
                includeGroup("io.github.kerneldroid")
            }
        }
        val gprUser = providers.gradleProperty("gpr.user").orNull ?: providers.environmentVariable("GITHUB_ACTOR").orNull
        val gprKey = providers.gradleProperty("gpr.key").orNull ?: providers.environmentVariable("GITHUB_TOKEN").orNull
        if (!gprUser.isNullOrBlank() && !gprKey.isNullOrBlank()) {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/kerneldroid/nightzuku-api")
                credentials {
                    username = gprUser
                    password = gprKey
                }
                content {
                    includeGroup("io.github.kerneldroid")
                }
            }
        }
    }
}
rootProject.name = "KArchiver"
include(":app")

val karchiverTextDir = providers.gradleProperty("karchiver.tools.dir").orNull
    ?.let(::file)
    ?: listOf(
        file("karchiver-tools/karchiver-text"),
        file("../karchiver-tools/karchiver-text")
    ).firstOrNull { it.isDirectory }
    ?: file("karchiver-tools/karchiver-text")
require(karchiverTextDir.isDirectory) {
    "Missing :karchiver-text module directory at ${karchiverTextDir.absolutePath}. Run 'git submodule update --init --recursive'."
}
include(":karchiver-text")
project(":karchiver-text").projectDir = karchiverTextDir
