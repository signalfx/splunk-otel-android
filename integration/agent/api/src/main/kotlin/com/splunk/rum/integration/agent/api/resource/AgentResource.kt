package com.splunk.rum.integration.agent.api.resource

import android.content.Context
import android.os.Build
import com.splunk.rum.agent.common.utils.extensions.appVersion
import com.splunk.rum.integration.agent.api.AgentConfiguration
import com.splunk.rum.integration.agent.api.BuildConfig
import io.opentelemetry.sdk.resources.Resource

internal object AgentResource {

    private const val OS_DESCRIPTION_TEMPLATE = "Android Version %s (Build %s API level %s)"
    private const val FALLBACK_VERSION = "0.0.0"

    private const val KEY_APP = "app"
    internal const val KEY_APP_VERSION = "app.version"
    internal const val KEY_APP_INSTALLATION_ID = "app.installation.id"
    internal const val KEY_APP_PREVIOUS_VERSION = "app.previous_version"
    private const val KEY_DEPLOYMENT_ENVIRONMENT = "deployment.environment.name"
    private const val KEY_RUM_SDK_VERSION = "rum.sdk.version"
    private const val KEY_DEVICE_ID = "device.id"
    private const val KEY_DEVICE_MODEL_NAME = "device.model.name"
    private const val KEY_DEVICE_MANUFACTURER = "device.manufacturer"
    private const val KEY_OD_NAME = "os.name"
    private const val KEY_OS_TYPE = "os.type"
    private const val KEY_OS_VERSION = "os.version"
    private const val KEY_OS_DESCRIPTION = "os.description"
    private const val KEY_SPLUNK_RUM_VERSION = "splunk.rumVersion"
    private const val KEY_PROCESS_RUNTIME_NAME = "process.runtime.name"
    private const val KEY_SERVICE_NAME = "service.name"

    /**
     * Builds a complete Resource by combining:
     * - Default OpenTelemetry attributes
     * - AgentConfiguration-specific attributes
     * - Device and OS-specific attributes
     */
    internal fun allResource(
        context: Context,
        appInstallationID: String,
        appPreviousVersion: String?,
        agentConfiguration: AgentConfiguration
    ): Resource = Resource
        .getDefault()
        .merge(agentConfigResource(context, appInstallationID, appPreviousVersion, agentConfiguration))
        .merge(buildResource())
        .merge(sessionReplayResource())

    /**
     * The value reported as `app.version`: the configured version, else the package version name, else `0.0.0`.
     */
    internal fun appVersion(context: Context, agentConfiguration: AgentConfiguration): String =
        agentConfiguration.appVersion ?: context.appVersion ?: FALLBACK_VERSION

    private fun agentConfigResource(
        context: Context,
        appInstallationID: String,
        appPreviousVersion: String?,
        agentConfiguration: AgentConfiguration
    ): Resource = Resource.empty().toBuilder()
        .put(KEY_APP, agentConfiguration.appName)
        .put(KEY_APP_VERSION, appVersion(context, agentConfiguration))
        .put(KEY_APP_INSTALLATION_ID, appInstallationID)
        .apply {
            // Omitted rather than emitted as an empty string when there is no previous version.
            if (!appPreviousVersion.isNullOrBlank()) put(KEY_APP_PREVIOUS_VERSION, appPreviousVersion)
        }
        .put(KEY_DEPLOYMENT_ENVIRONMENT, agentConfiguration.deploymentEnvironment)
        .build()

    private fun buildResource(): Resource = Resource.empty().toBuilder()
        .put(KEY_RUM_SDK_VERSION, BuildConfig.VERSION_NAME)
        .put(KEY_DEVICE_ID, Build.MODEL)
        .put(KEY_DEVICE_MODEL_NAME, Build.MODEL)
        .put(KEY_DEVICE_MANUFACTURER, Build.MANUFACTURER)
        .put(KEY_OD_NAME, "Android")
        .put(KEY_OS_TYPE, "linux")
        .put(KEY_OS_VERSION, Build.VERSION.RELEASE)
        .put(KEY_OS_DESCRIPTION, OS_DESCRIPTION_TEMPLATE.format(Build.VERSION.RELEASE, Build.ID, Build.VERSION.SDK_INT))
        .build()

    private fun sessionReplayResource(): Resource = Resource.empty().toBuilder()
        .put(KEY_SPLUNK_RUM_VERSION, BuildConfig.VERSION_NAME)
        .put(KEY_PROCESS_RUNTIME_NAME, "mobile")
        .put(KEY_SERVICE_NAME, "unknown_service")
        .build()
}
