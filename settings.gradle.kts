rootProject.name = "multilist"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

// The shared model and sync rules, used by the server and every client.
include(":core")
// The sharing server.
include(":server")
// The web app, which the sharing server serves.
include(":web")
// The MCP server, through which an AI assistant reads and changes checklists.
include(":mcp")
// The iPhone app, which Xcode builds; on a Mac with Xcode, `./gradlew build` checks that it compiles.
include(":ios")
// The plain-Java parts of the Android app that the JVM tests use.
include(":client-jvm")
// The model, file-format, and client-server tests.
include(":tests")
