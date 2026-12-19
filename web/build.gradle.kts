// The web app: a page that runs the core's JavaScript build. The sharing server serves it at /app/.

plugins {
    base
}

val coreLibrary = project(":core").layout.buildDirectory.dir("dist/js/productionLibrary")

// The core library, where the TypeScript compiler and the page find it: ./core/multilist-core.mjs.
val stageCore by tasks.registering(Sync::class) {
    dependsOn(":core:jsNodeProductionLibraryDistribution")
    from(coreLibrary) {
        include("*.mjs", "*.d.mts")
    }
    into(layout.buildDirectory.dir("staged/core"))
}

// Type-checks and compiles src with the TypeScript compiler that the Kotlin build installs from
// kotlin-js-store/package-lock.json.
val compileTypeScript by tasks.registering(Exec::class) {
    group = "build"
    description = "Compiles the web app's TypeScript."
    dependsOn(stageCore, ":kotlinNpmInstall")
    val compiler = rootProject.layout.buildDirectory.file("js/node_modules/typescript/bin/tsc")
    inputs.dir("src")
    inputs.file("tsconfig.json")
    inputs.dir(layout.buildDirectory.dir("staged"))
    outputs.dir(layout.buildDirectory.dir("tsc"))
    commandLine("node", compiler.get().asFile.absolutePath, "-p", file("tsconfig.json").absolutePath)
}

// The site as served: the page, its compiled script, and the core library. The page loads the
// script and style sheet through v/VERSION/, a path that the server maps to the site itself, so
// that a browser fetches them afresh whenever they change. The script's imports are relative,
// so the core library comes through the same path. VERSION, a hash of the site's other files,
// is in version.txt for the server.
val site by tasks.registering(Sync::class) {
    group = "build"
    description = "Assembles the web app in build/site."
    from("src") {
        exclude("**/*.ts")
    }
    from(compileTypeScript)
    from(stageCore) {
        exclude("*.d.mts")
        into("core")
    }
    into(layout.buildDirectory.dir("site"))
    doLast {
        val dir = destinationDir
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        dir.walkTopDown().filter { it.isFile && it.name != "index.html" }
            .sortedBy { it.relativeTo(dir).invariantSeparatorsPath }
            .forEach {
                digest.update(it.relativeTo(dir).invariantSeparatorsPath.toByteArray())
                digest.update(it.readBytes())
            }
        val version = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        val page = dir.resolve("index.html")
        var html = page.readText()
        for (reference in listOf("src=\"app.js\"", "href=\"style.css\"")) {
            check(reference in html) { "index.html no longer has $reference" }
            html = html.replace(reference, reference.replaceFirst("\"", "\"v/$version/"))
        }
        page.writeText(html)
        dir.resolve("version.txt").writeText(version)
    }
}

tasks.named("assemble") {
    dependsOn(site)
}

// Drives the page in headless Chrome against a local debug server. It runs with the checks when
// Chrome is installed: set CHROME to its path if it is not in a standard place.
val chrome = listOfNotNull(
    System.getenv("CHROME"),
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
).firstOrNull { File(it).canExecute() }

val browserTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs test/check-page.mjs: the web app in headless Chrome against a local server."
    dependsOn(":server:installDist")
    val script = file("test/check-page.mjs")
    val lib = project(":server").layout.buildDirectory.dir("install/server/lib")
    inputs.file(script)
    inputs.dir(lib)
    outputs.upToDateWhen { false }
    commandLine(listOfNotNull("node", script.absolutePath, lib.get().asFile.absolutePath, chrome))
}

tasks.named("check") {
    dependsOn(compileTypeScript)
    if (chrome != null) {
        dependsOn(browserTest)
    } else {
        doLast { logger.warn("Skipped the web app's browser test: set CHROME to the path of Chrome or Chromium.") }
    }
}
