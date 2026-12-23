plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

dependencies {
    implementation(project(":relay"))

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
