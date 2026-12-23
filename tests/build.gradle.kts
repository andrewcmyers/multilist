// The tests are standalone programs that check with Java assertions. Each runs as a task,
// from the repository root, where the fixtures and the legacy todo.mlist live.
plugins {
    java
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
}

sourceSets {
    main {
        java.setSrcDirs(listOf("../test"))
        resources.setSrcDirs(emptyList<String>())
    }
    test {
        java.setSrcDirs(emptyList<String>())
        resources.setSrcDirs(emptyList<String>())
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":server"))
    implementation(project(":client-jvm"))
    implementation(libs.json)
}

// Task name to test class, relative to edu.cornell.cs.multilist.
val unitTests = mapOf(
    "ioTest" to "IOTest",
    "fixtureTest" to "FixtureTest",
    "wireTest" to "sharing.WireTest",
    "storageTest" to "StorageTest",
    "protocolTest" to "sharing.ProtocolTest",
    "docExamplesTest" to "DocExamplesTest",
)

val unitTestTasks = unitTests.map { (task, name) ->
    tasks.register<JavaExec>(task) {
        group = "verification"
        description = "Runs $name."
        mainClass = "edu.cornell.cs.multilist.$name"
        classpath = sourceSets.main.get().runtimeClasspath
        // A legacy calendar date converts to milliseconds in the local time zone.
        jvmArgs("-ea", "-Duser.timezone=UTC")
        workingDir = rootDir
    }
}

// Runs the client-server scenarios against real server processes. Properties:
// -Phistories=COUNT sets the convergence histories per topology (default 24), and
// -PmysqlConfig=FILE runs them against the empty MySQL test database that FILE configures.
val concurrentSyncTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Runs the concurrent sync scenarios against a temporary server."
    mainClass = "edu.cornell.cs.multilist.sharing.ConcurrentSyncTest"
    classpath = sourceSets.main.get().runtimeClasspath
    jvmArgs("-ea")
    workingDir = rootDir
    val histories = providers.gradleProperty("histories").orElse("24")
    val mysqlConfig = providers.gradleProperty("mysqlConfig")
    val scratch = temporaryDir
    // The server processes and test state go in this task's own temporary directory.
    systemProperty("java.io.tmpdir", scratch.absolutePath)
    // Each run must start from fresh state, so it is never up to date.
    outputs.upToDateWhen { false }
    doFirst {
        scratch.deleteRecursively()
        scratch.mkdirs()
        val arguments = mutableListOf(File(scratch, "state.json").absolutePath, histories.get())
        if (mysqlConfig.isPresent) arguments += listOf("--mysql", File(mysqlConfig.get()).absolutePath)
        args = arguments
    }
}

tasks.named("check") {
    // The core's own tests, which run on the JVM and in Node.js.
    dependsOn(":core:check")
    // The web app, in a browser if one is installed.
    dependsOn(":web:check")
    dependsOn(unitTestTasks)
    dependsOn(concurrentSyncTest)
}
