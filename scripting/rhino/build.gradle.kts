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

dependencies {
    implementation(projects.scripting.api)
    implementation(projects.core.common)
    implementation(libs.rhino)
    implementation(libs.bundles.coroutines)
    implementation(libs.bundles.serialization)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}