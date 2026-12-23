plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

dependencies {
    implementation(project(":relay"))
}

application {
    mainClass.set("relay.mac.MainKt")
}
