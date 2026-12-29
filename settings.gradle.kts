pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
// Published builds resolve only public repositories. Local Nightzuku artifacts
// are an explicit developer opt-in, never an F-Droid input.
val fdroidBuild = providers.gradleProperty("karchiver.fdroid")
    .map { it.toBooleanStrict() }.orElse(false).get()
val localNightzuku = providers.gradleProperty("karchiver.localNightzuku")
    .map { it.toBooleanStrict() }.orElse(false).get()
require(!(fdroidBuild && localNightzuku)) { "F-Droid builds must use published dependencies" }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        if (localNightzuku) mavenLocal {
            content {
                includeGroup("io.github.kerneldroid")
            }
        }
    }
}
rootProject.name = "KArchiver"
include(":app")

val toolsOverride = providers.gradleProperty("karchiver.tools.dir").orNull
require(!fdroidBuild || toolsOverride == null) { "F-Droid must build the pinned tools submodule" }
val karchiverTextDir = if (fdroidBuild) file("karchiver-tools/karchiver-text") else toolsOverride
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
