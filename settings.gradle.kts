import java.io.File

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // The Valenced plugin API, vendored under libs/ so a clone builds without
        // any registry credentials. Regenerate with publishToMavenLocal in the
        // Valenced checkout, then copy ~/.m2/repository/app into libs/app.
        maven(url = uri("libs"))
        // Xposed API (provided by the framework at runtime).
        maven(url = "https://api.xposed.info/")
    }
}

rootProject.name = "valenced-voice-transcript"

val pluginRoots = listOf("plugins", "themes")

// Each `plugins/<name>/` or `themes/<name>/` folder with Kotlin sources (`src/main`) is a native plugin module (`:plugins:<name>` or `:themes:<name>`).
// Plugins without `src/main` are JS-only and are packaged without a Gradle project.
pluginRoots.forEach { root ->
    file(root).listFiles()
        ?.filter { it.isDirectory && File(it, "src/main").isDirectory }
        ?.sortedBy { it.name }
        ?.forEach { dir -> include(":$root:${dir.name}") }
}
