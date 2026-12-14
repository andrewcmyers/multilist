plugins {
    java
    application
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
}

sourceSets {
    main {
        java.setSrcDirs(listOf("src"))
        resources.setSrcDirs(emptyList<String>())
    }
    test {
        java.setSrcDirs(emptyList<String>())
        resources.setSrcDirs(emptyList<String>())
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.json)
}

// The web app, which the server serves at /app/ from its resources under web/.
tasks.processResources {
    from(project(":web").tasks.named("site")) {
        into("web")
    }
}

application {
    mainClass = "edu.cornell.cs.multilist.server.SharingServer"
}
