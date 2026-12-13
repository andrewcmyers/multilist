import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    // The Android app compiles for Java 8, so the core does too.
    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_1_8
        }
    }
    // The web client. The tests run in Node.js.
    js {
        nodejs()
    }
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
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
