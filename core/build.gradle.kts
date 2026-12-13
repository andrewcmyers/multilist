import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    // The Android app compiles for Java 8, so the core does too.
    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_1_8
            // Make assert() behave as in Java: skip evaluating its argument unless -ea is set.
            freeCompilerArgs.add("-Xassertions=jvm")
        }
    }
    sourceSets {
        jvmMain.dependencies {
            // Android provides org.json itself. The server and tests add their own copy.
            compileOnly(libs.json)
        }
    }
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
