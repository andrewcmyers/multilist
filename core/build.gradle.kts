import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    // Platform.kt declares expect classes, with an actual class for each platform. Kotlin calls
    // these Beta and warns unless the build acknowledges them.
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    // The Android app compiles for Java 8, so the core does too.
    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_1_8
        }
    }
    // The web client: an ES module with TypeScript definitions, which the page loads. The tests
    // run in Node.js.
    js {
        nodejs()
        useEsModules()
        binaries.library()
        generateTypeScriptDefinitions()
    }
    // The iPhone app (ios/), as the MultiListCore framework, for devices and for the simulator on
    // Apple silicon. Apple's tools run only on macOS, so other hosts, such as the server's, skip it.
    if (System.getProperty("os.name").startsWith("Mac")) {
        val xcframework = XCFramework("MultiListCore")
        listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
            target.binaries.framework {
                baseName = "MultiListCore"
                isStatic = true
                xcframework.add(this)
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            // Part of the core's API: the JSON codecs take and return its JSON values.
            api(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmMain.dependencies {
            // Android provides org.json itself. The server and tests add their own copy.
            compileOnly(libs.json)
        }
    }
}

// The golden files in test/fixtures, as Kotlin string constants, so that the common tests can
// use them on every platform without file access.
val testFixtures by tasks.registering {
    val fixtures = listOf("state.json", "wire.txt").map { rootProject.file("test/fixtures/$it") }
    val output = layout.buildDirectory.dir("generated/fixtures/kotlin")
    inputs.files(fixtures)
    outputs.dir(output)
    doLast {
        val text = StringBuilder()
        text.append("package edu.cornell.cs.multilist\n\n")
        text.append("// Generated from test/fixtures by the testFixtures task.\n")
        text.append("object Fixtures {\n")
        for (fixture in fixtures) {
            val content = fixture.readText()
            check(!content.contains("\"\"\"")) { "$fixture cannot be a raw string." }
            val name = fixture.name.uppercase().replace('.', '_')
            text.append("    const val $name = \"\"\"").append(content.replace("$", "\${'$'}")).append("\"\"\"\n")
        }
        text.append("}\n")
        val file = output.get().file("Fixtures.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(text.toString())
    }
}

kotlin.sourceSets.commonTest {
    kotlin.srcDir(testFixtures)
}

// Uses the built JavaScript library through its exported API, as the web page does.
val jsLibraryTest by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs src/jsLibraryTest against the production JavaScript library."
    dependsOn("jsNodeProductionLibraryDistribution")
    val script = file("src/jsLibraryTest/check-library.mjs")
    val library = layout.buildDirectory.file("dist/js/productionLibrary/multilist-core.mjs")
    inputs.file(script)
    inputs.dir(layout.buildDirectory.dir("dist/js/productionLibrary"))
    commandLine("node", script.absolutePath, library.get().asFile.absolutePath)
}

tasks.named("check") {
    dependsOn(jsLibraryTest)
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 8
    options.compilerArgs.add("-Xlint:-options")
}

// The core and the libraries it needs at run time, for build-apk.sh to compile and dex with the app.
val androidLibs by tasks.registering(Sync::class) {
    from(tasks.named("jvmJar"))
    from(configurations.named("jvmRuntimeClasspath")) {
        exclude("annotations-*.jar")
    }
    into(layout.buildDirectory.dir("android-libs"))
}
