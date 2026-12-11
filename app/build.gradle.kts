import com.splunk.rum.httpurlconnection.auto.plugin.HttpURLInstrumentationPlugin
import com.splunk.rum.okhttp3.auto.plugin.OkHttp3InstrumentationPlugin
import plugins.ConfigAndroidApp
import java.net.InetAddress

plugins {
    id("com.android.application")
    id("kotlin-android")
    id("net.bytebuddy.byte-buddy-gradle-plugin") version Dependencies.bytebuddyVersion apply false
    // Uncomment this to test the published HTTP auto-instrumentation plugins the way a customer app applies them.
    // Also comment out the plugin sources in buildSrc/build.gradle.kts, see "Sample Application" in README.md.
    //id("com.splunk.rum-okhttp3-auto-plugin") version Configurations.sdkVersionName
    //id("com.splunk.rum-httpurlconnection-auto-plugin") version Configurations.sdkVersionName
    // Uncomment this to test mapping file plugin
    //id("com.splunk.rum-mapping-file-plugin") version Configurations.sdkVersionName
}

apply<ConfigAndroidApp>()

/**
 * OkHttp3 and HttpURLConnection auto-instrumentation built from the repository sources. The plugins are compiled
 * in buildSrc and the agents they add are substituted by the local projects, so the app uses the current code.
 * It is on in CI and off locally, because it makes incremental builds much slower. Enable it locally with
 * `-PsplunkHttpAutoInstrumentation=true`, disable it in CI with `-PsplunkHttpAutoInstrumentation=false`.
 * Keep it off when testing the published plugins. See "Sample Application" in README.md.
 */
val httpAutoInstrumentation = findProperty("splunkHttpAutoInstrumentation")?.toString()?.toBoolean()
    ?: (System.getenv("CI") == "true")

if (httpAutoInstrumentation) {
    apply<OkHttp3InstrumentationPlugin>()
    apply<HttpURLInstrumentationPlugin>()

    // Only the Byte Buddy classpaths: a substitution in every configuration makes Gradle resolve them all
    // at configuration time.
    configurations.matching { it.name.endsWith("ByteBuddyClasspath") }.configureEach {
        resolutionStrategy.dependencySubstitution {
            substitute(module("com.splunk:rum-okhttp3-auto-agent"))
                .using(project(":instrumentation:buildtime:okhttp3-auto:agent"))
            substitute(module("com.splunk:rum-httpurlconnection-auto-agent"))
                .using(project(":instrumentation:buildtime:httpurlconnection-auto:agent"))
        }
    }
}

// Uncomment this to test the mapping file plugin with custom configuration
//splunkRum {
//    enabled = true
//    failBuildOnUploadFailure = false
//    apiAccessToken = "your-api-access-token"
//    realm = "us0"
//}

android {
    namespace = "com.splunk.app"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.splunk.app"
        versionCode = Configurations.sdkVersionCode
        versionName = Configurations.sdkVersionName

        // Read from global gradle.properties (~/.gradle/gradle.properties)
        // If not found, fallback to empty string
        val realm = project.findProperty("splunkRealm") as? String ?: ""
        val token = project.findProperty("splunkRumAccessToken") as? String ?: ""

        buildConfigField("String", "SPLUNK_REALM", "\"$realm\"")
        buildConfigField("String", "SPLUNK_RUM_ACCESS_TOKEN", "\"$token\"")
    }

    buildTypes {
        getByName("debug") {
            resValue("bool", "leak_canary_add_launcher_icon", "false")
            val ip = InetAddress.getLocalHost().hostAddress
            buildConfigField("String", "IP_ADDRESS", "\"$ip\"")
        }
        getByName("release") {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    testOptions {
        unitTests.apply {
            isIncludeAndroidResources = true
        }
    }

    buildFeatures {
        viewBinding = true
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = AppDependencies.Android.Compose.compilerVersion
    }

    packagingOptions {
        resources {
            excludes += "META-INF/AL2.0"
            excludes += "META-INF/LGPL2.1"
        }
    }

    lint {
        abortOnError = false
    }
}

dependencies {

    implementation(project(":agent"))

    implementation(AppDependencies.kotlinStdlib)

    implementation(AppDependencies.Android.appcompat)
    implementation(AppDependencies.Android.constraintLayout)
    implementation(AppDependencies.Android.activityKtx)
    implementation(AppDependencies.Android.fragmentKtx)
    implementation(AppDependencies.Android.material)

    /**
     * Okio must be explicitly included since a newer version is being enforced than what is transitively used by OkHttp.
     */
    implementation(AppDependencies.okhttp)
    implementation(AppDependencies.okio)

    implementation(AppDependencies.Android.Compose.ui)
    implementation(AppDependencies.Android.Compose.material)
    implementation(AppDependencies.Android.Compose.uiToolingPreview)
    implementation(AppDependencies.Android.Compose.activityCompose)
    implementation(AppDependencies.Android.Compose.navigationCompose)
    debugImplementation(AppDependencies.Android.Compose.uiTooling)

    debugImplementation(AppDependencies.leakCanary)
}

tasks.register<Exec>("startOtelCollectorForTests") {
    group = "docker"
    description = "Start services defined in docker-compose.yaml"
    commandLine("docker-compose", "-f", "docker-compose.yaml", "up", "-d")
}
