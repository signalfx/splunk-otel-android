import plugins.ConfigAndroidLibrary
import plugins.ConfigPublish
import utils.artifactIdProperty
import utils.artifactPrefix
import utils.integrationPrefix
import utils.versionProperty

plugins {
    id("com.android.library")
    id("kotlin-android")
}

apply<ConfigAndroidLibrary>()
apply<ConfigPublish>()

ext {
    set(artifactIdProperty, "$artifactPrefix$integrationPrefix${project.name}")
    set(versionProperty, Configurations.sdkVersionName)
}

android {
    namespace = "com.splunk.rum.integration.startup"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    implementation(project(":integration:agent:internal"))
    implementation(project(":instrumentation:runtime:startup"))
    implementation(project(":common:otel"))

    implementation(Dependencies.Common.logger)
    implementation(Dependencies.Common.utils)

    testImplementation(Dependencies.Test.junit)
    androidTestImplementation(Dependencies.Test.junit)
    androidTestImplementation(Dependencies.Test.androidXTestCore)
    androidTestImplementation(Dependencies.Test.androidXTestJunit)
    androidTestImplementation(Dependencies.Test.androidXTestRunner)
}
