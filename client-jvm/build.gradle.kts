// Compiles the Android app's file import/export and HTTP client, which use no Android APIs,
// so that the JVM tests can drive the client side of sharing.
plugins {
    `java-library`
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 8
    options.compilerArgs.add("-Xlint:-options")
}

sourceSets {
    main {
        java {
            setSrcDirs(listOf("../src"))
            include("edu/cornell/cs/multilist/IO.java", "edu/cornell/cs/multilist/sharing/SharingClient.java")
        }
        resources.setSrcDirs(emptyList<String>())
    }
    test {
        java.setSrcDirs(emptyList<String>())
        resources.setSrcDirs(emptyList<String>())
    }
}

dependencies {
    api(project(":core"))
    compileOnly(libs.json)
}
