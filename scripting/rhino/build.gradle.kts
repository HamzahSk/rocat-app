plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.rocat.scripting.rhino"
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

// CI must show WHY a test failed, not just the test name.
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
    implementation(libs.rhino)
    implementation(libs.bundles.coroutines)
    implementation(libs.bundles.serialization)

    testImplementation(libs.junit)
    // Jar polos zstd-jni (native desktop) untuk unit test JVM; runtime Android memakai varian @aar.
    testImplementation(libs.zstd.jni)
    testImplementation(libs.okhttp.mockwebserver)
}