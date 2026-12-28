import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "top.supergeoff.relais"
    compileSdk = 35
    defaultConfig {
        applicationId = "top.supergeoff.relais"
        minSdk = 31
        targetSdk = 35
        versionCode = 8
        versionName = "2.3.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        abortOnError = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":relay"))
    testImplementation("junit:junit:4.13.2")
    testImplementation(testFixtures(project(":relay")))
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.3.2")
}
