import plugins.ConfigAndroidLibrary
import plugins.ConfigPublish
import utils.artifactIdProperty
import utils.artifactPrefix
import utils.integrationPrefix
import utils.versionProperty

plugins {
    id("com.android.library")
    id("kotlin-android")
    id("kotlin-parcelize")
}

apply<ConfigAndroidLibrary>()
apply<ConfigPublish>()

ext {
    set(artifactIdProperty, "$artifactPrefix$integrationPrefix${project.name}")
    set(versionProperty, Configurations.sdkVersionName)
}

android {
    namespace = "com.splunk.rum.integration.webview"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    implementation(project(":integration:agent:api"))

    testImplementation(Dependencies.Test.junit)

    androidTestImplementation(Dependencies.Test.junit)
    androidTestImplementation(Dependencies.Test.androidXTestCore)
    androidTestImplementation(Dependencies.Test.androidXTestJunit)
    androidTestImplementation(Dependencies.Test.androidXTestRunner)
}
