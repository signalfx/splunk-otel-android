package plugins

import Configurations
import Dependencies
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.apply
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType

class ConfigAndroidLibrary : Plugin<Project> by local plugin {
    apply<ConfigLint>()
    apply<ConfigJacoco>()

    if (providers.gradleProperty("splunk.startupAndroidTestOnly").orNull == "true" &&
        path != ":integration:startup"
    ) {
        // AGP reads test lint models from dependencies, even for tests that do not run.
        extensions.configure<LibraryAndroidComponentsExtension> {
            beforeVariants { it.enableAndroidTest = false }
        }
    }

    tasks.withType<Test> {
        systemProperty(
            "robolectric.dependency.repo.url",
            "https://maven-central.storage-download.googleapis.com/maven2"
        )
    }

    android {
        buildFeatures {
            buildConfig = true
        }

        compileSdk = Configurations.Android.compileVersion

        defaultConfig {
            minSdk = Configurations.Android.minVersion
            targetSdk = Configurations.Android.targetVersion

            consumerProguardFiles("consumer-rules.pro")

            buildConfigField("String", "VERSION_NAME", "\"${Configurations.sdkVersionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${Configurations.sdkVersionCode}\"")
        }

        compileOptions {
            sourceCompatibility = Configurations.Compilation.sourceCompatibility
            targetCompatibility = Configurations.Compilation.targetCompatibility
        }

        kotlinOptions {
            jvmTarget = Configurations.Compilation.jvmTarget
            freeCompilerArgs = listOf("-opt-in=kotlin.RequiresOptIn")
        }

        testOptions {
            unitTests.isIncludeAndroidResources = true
        }

        buildTypes {
            debug {
                enableAndroidTestCoverage = true
                enableUnitTestCoverage = true
            }
        }

        testCoverage {
            // AGP's default JaCoCo (0.8.11) cannot instrument Java 24+ classes, such as those in byte-buddy.
            jacocoVersion = Dependencies.jacocoVersion
        }
    }
}
