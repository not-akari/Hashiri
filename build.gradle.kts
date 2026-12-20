plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

group = "com.notakari"
version = "0.1.0"

kotlin {
    jvmToolchain(21)
    jvm()
    explicitApi()

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutinesCore)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
            implementation(libs.quickjs)
        }
        jvmMain.dependencies {
            implementation(libs.ktor.client.okhttp)
        }
    }
}
