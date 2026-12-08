plugins {
    `kotlin-dsl`
}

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
    implementation("net.bytebuddy:byte-buddy-gradle-plugin:1.18.17")
}
