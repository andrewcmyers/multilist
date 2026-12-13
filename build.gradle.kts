import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsPlugin
import org.jetbrains.kotlin.gradle.targets.js.nodejs.NodeJsRootPlugin

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
}

// The JavaScript tests use the installed Node.js and npm (see gradle.properties), not copies
// that Gradle downloads from outside the declared repositories.
allprojects {
    plugins.withType<NodeJsRootPlugin> { the<NodeJsEnvSpec>().download = false }
    plugins.withType<NodeJsPlugin> { the<NodeJsEnvSpec>().download = false }
}
