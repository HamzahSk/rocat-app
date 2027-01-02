plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.rocat.scripting.api"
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

// zstd-jni: varian @aar membawa jni/<abi>/libzstd-jni-*.so untuk Android
// (jar polosnya berisi native desktop ~6,5 MB dan tidak bisa di-load bionic).
// Unit test JVM tidak bisa memakai .so Android, jadi runtime test diganti
// jar polos (native linux/amd64 di dalam jar) — pola yang sama dengan
// substitusi quickjs-kt di scripting/quickjs.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("com.github.luben:zstd-jni"))
            .using(module("com.github.luben:zstd-jni:1.6.0-3"))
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
    implementation(projects.core.common)
    implementation(libs.bundles.serialization)
    implementation(libs.bundles.coroutines)
    implementation(libs.jsoup)
    implementation(libs.zstd.jni) {
        artifact { type = "aar" }
    }

    testImplementation(libs.junit)
    // Jar polos zstd-jni (native desktop) untuk unit test JVM; runtime Android memakai varian @aar.
    testImplementation(libs.zstd.jni)
}
