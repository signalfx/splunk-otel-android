plugins {
    `kotlin-dsl`
}

// Compiles the HTTP auto-instrumentation plugins from source for the sample app, see app/build.gradle.kts.
// Comment this out to test the published plugins: these classes would be used instead of the published ones.
kotlin {
    sourceSets.named("main") {
        kotlin.srcDirs(
            "../instrumentation/buildtime/okhttp3-auto/plugin/src/main/kotlin",
            "../instrumentation/buildtime/httpurlconnection-auto/plugin/src/main/kotlin"
        )
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:1.8.0")
    implementation("com.android.tools.build:gradle:8.6.0")
}
