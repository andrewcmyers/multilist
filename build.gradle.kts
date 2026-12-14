import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootPlugin

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
}

// The JavaScript tests use the installed Node.js and npm (see gradle.properties), not copies
// that Gradle downloads from outside the declared repositories.
allprojects {
    plugins.withType<NodeJsRootPlugin> { the<NodeJsEnvSpec>().download = false }
    plugins.withType<NodeJsPlugin> { the<NodeJsEnvSpec>().download = false }
}

// The Android app, which build-apk.sh builds with the Android SDK's tools, at the version in
// gradle.properties. `./gradlew build` includes it when the SDK and the signing files that the
// script needs are installed.
val versionCode = providers.gradleProperty("multilist.versionCode").get()
val versionName = providers.gradleProperty("multilist.versionName").get()
val sdk = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
    "${System.getProperty("user.home")}/Library/Android/sdk").map(::File).firstOrNull { it.isDirectory }
val signing = File(System.getenv("MULTILIST_SIGNING_DIR") ?: "${System.getProperty("user.home")}/.android/multilist-local-signing")
val canBuildApk = sdk != null && File(signing, "multilist-local.p12").canRead() && File(signing, "password").canRead()

val apk by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the signed Android app with build-apk.sh."
    dependsOn(":core:androidLibs")
    inputs.dir("src")
    inputs.dir("res")
    inputs.files("AndroidManifest.xml", "project.properties", "build-apk.sh")
    inputs.dir(project(":core").layout.buildDirectory.dir("android-libs"))
    inputs.property("version", "$versionCode $versionName")
    outputs.file(layout.buildDirectory.file("MultiLists-$versionName-$versionCode.apk"))
    commandLine("./build-apk.sh", "--core-built", versionCode, versionName)
}

tasks.named("build") {
    if (canBuildApk) {
        dependsOn(apk)
    } else {
        doLast { logger.warn("Skipped the Android app: it needs the Android SDK and the signing files in $signing.") }
    }
}
