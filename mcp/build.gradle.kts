// The MCP server, through which an AI assistant reads and changes checklists. It runs under
// Node.js with the core's JavaScript build, as one more device signed in to the user's account.

plugins {
    base
}

val coreLibrary = project(":core").layout.buildDirectory.dir("dist/js/productionLibrary")

// The core library, where the TypeScript compiler and the server find it: ./core/multilist-core.mjs.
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
    description = "Compiles the MCP server's TypeScript."
    dependsOn(stageCore, ":kotlinNpmInstall")
    val compiler = rootProject.layout.buildDirectory.file("js/node_modules/typescript/bin/tsc")
    inputs.dir("src")
    inputs.file("tsconfig.json")
    inputs.dir(layout.buildDirectory.dir("staged"))
    outputs.dir(layout.buildDirectory.dir("tsc"))
    commandLine("node", compiler.get().asFile.absolutePath, "-p", file("tsconfig.json").absolutePath)
}

// The server as run: build/dist/main.js, with the core library beside it.
val dist by tasks.registering(Sync::class) {
    group = "build"
    description = "Assembles the MCP server in build/dist."
    from(compileTypeScript)
    from(stageCore) {
        exclude("*.d.mts")
        into("core")
    }
    into(layout.buildDirectory.dir("dist"))
    doLast {
        destinationDir.resolve("package.json").writeText("{ \"type\": \"module\" }\n")
    }
}

tasks.named("assemble") {
    dependsOn(dist)
}

val mcpTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs test/check-mcp.mjs: the MCP server over standard input and output against a local server."
    dependsOn(dist, ":server:installDist")
    val script = file("test/check-mcp.mjs")
    val lib = project(":server").layout.buildDirectory.dir("install/server/lib")
    val distribution = layout.buildDirectory.dir("dist")
    inputs.file(script)
    inputs.dir(lib)
    inputs.dir(distribution)
    outputs.upToDateWhen { false }
    commandLine("node", script.absolutePath, lib.get().asFile.absolutePath, distribution.get().asFile.absolutePath)
}

tasks.named("check") {
    dependsOn(mcpTest)
}
