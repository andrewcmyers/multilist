// The iPhone app, which Xcode builds from MultiList.xcodeproj. On a Mac with Xcode, `./gradlew build`
// compiles it for the simulator, unsigned, so that a change to the core that breaks the Swift code
// fails the build. Install it on a phone from Xcode.

plugins {
    base
}

val onMac = System.getProperty("os.name").startsWith("Mac")
// The developer directory that xcodebuild uses: an Xcode app, not just the command-line tools.
val hasXcode = onMac && providers.exec {
    commandLine("xcode-select", "-p")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim().endsWith(".app/Contents/Developer")

if (hasXcode) {
    val coreFramework = project(":core").layout.buildDirectory.dir("bin/iosSimulatorArm64/debugFramework")
    val derivedData = layout.buildDirectory.dir("DerivedData")

    val compileApp by tasks.registering(Exec::class) {
        group = "build"
        description = "Compiles the iPhone app for the simulator with xcodebuild, without signing it."
        dependsOn(":core:linkDebugFrameworkIosSimulatorArm64")
        inputs.dir("MultiList")
        inputs.dir("MultiList.xcodeproj").optional()
        inputs.files("Info.plist", "build-core.sh")
        inputs.dir(coreFramework)
        outputs.dir(derivedData.map { it.dir("Build/Products/Debug-iphonesimulator/MultiList.app") })
        commandLine(
            "xcodebuild", "-quiet",
            "-project", file("MultiList.xcodeproj").absolutePath,
            "-scheme", "MultiList",
            "-configuration", "Debug",
            "-destination", "generic/platform=iOS Simulator",
            "-derivedDataPath", derivedData.get().asFile.absolutePath,
            "CODE_SIGNING_ALLOWED=NO",
            // Link the framework that Gradle built, and skip the Xcode phase that builds it.
            "MULTILIST_CORE_BUILT=YES",
            "FRAMEWORK_SEARCH_PATHS=${coreFramework.get().asFile.absolutePath}",
            "build",
        )
    }

    tasks.named("assemble") { dependsOn(compileApp) }
    tasks.named("check") { dependsOn(compileApp) }
} else if (onMac) {
    tasks.named("assemble") {
        doLast { logger.warn("Skipped the iPhone app: it needs Xcode, selected with xcode-select.") }
    }
}
