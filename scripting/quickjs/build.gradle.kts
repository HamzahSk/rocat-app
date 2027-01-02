plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.rocat.scripting.quickjs"
    compileSdk = 37

    defaultConfig {
        minSdk = 26
    }
    buildTypes {
        create("preview") {
            initWith(getByName("release"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}

// Local unit tests run on a desktop JVM, which cannot load the Android .so;
// substitute the -jvm artifact for unit-test runtime only (quickjs-kt README).
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("io.github.dokar3:quickjs-kt-android"))
            .using(module("io.github.dokar3:quickjs-kt-jvm:1.1.5"))
    }
}

// CI must show WHY a test failed (assertion message carries the engine's
// Failure text), not just the test name.
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = true
        showStandardStreams = true
    }
}

dependencies {
    implementation(projects.scripting.api)
    implementation(projects.core.common)
    implementation(libs.quickjs.kt)
    implementation(libs.bundles.coroutines)
    implementation(libs.bundles.serialization)

    testImplementation(libs.junit)
    // Jar polos zstd-jni (native desktop) untuk unit test JVM; runtime Android memakai varian @aar.
    testImplementation(libs.zstd.jni)
    testImplementation(libs.okhttp.mockwebserver)
}
