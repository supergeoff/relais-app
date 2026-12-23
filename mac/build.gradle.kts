plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

dependencies {
    implementation(project(":relay"))
    implementation("org.java-websocket:Java-WebSocket:1.6.1")
    // The library logs through SLF4J, and its messages could quote what goes through it.
    runtimeOnly("org.slf4j:slf4j-nop:2.0.13")

    testImplementation(testFixtures(project(":relay")))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")

    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}

application {
    mainClass.set("relay.mac.MainKt")
    applicationName = "badge-relais"
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8")
}
