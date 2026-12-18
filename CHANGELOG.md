# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

### Unreleased

##### Enhancements:
* Added `SessionConfiguration.allowBackgroundSessionCreation` (default `true`), which preserves background session creation. Set it to `false` to create sessions only after an Activity starts.
* Added `session.state.status` to distinguish an unavailable SDK, an active session, and waiting for the first or next session. Reading status never creates or ends a session.
* Added `session.start.app_state` to `session.start` events. It records whether an Activity was started when the session was created, with `unknown` when the SDK has yet to observe a started Activity.
* With `allowBackgroundSessionCreation = false`, Session Replay waits for a session selected for recording and pauses when there is no session. It can resume automatically in the next session selected for recording unless the app calls `stop()`. Recording chunks that cross a gap or a rotation between sessions are discarded. When a session reaches its maximum length while the app is in the foreground, the last recording chunk of that session, about 20 seconds at most, can be lost.

##### Breaking changes:
* Removed Android’s `deferredUntilForeground` setting and `enableBackgroundInstrumentationDeferredUntilForeground()` builder method. Valid telemetry can now upload in the background when an endpoint is configured. With `allowBackgroundSessionCreation = false`, signals that begin without a session are discarded. The SDK also drops spans and logs when OpenTelemetry's attribute limit (128 by default) prevents it from keeping their session assignment, and logs a warning the first time this happens. In this mode, the SDK drops spans if a span interceptor changes or removes the assigned `session.id`. Use a separate attribute for custom IDs.
* Foreground-aware sessions can run without a current session. `SessionState.id`, `start`, `lastActivity`, and `ISession.metadata` are now nullable. Check for `null` before using them, including when passing metadata to an integration. Java callers need explicit null checks. For example, Kotlin callers can use `SplunkRum.instance.session.state.id?.let { id -> /* use id */ }`.
* Removed the deprecated `SplunkRum.getRumSessionId()`. Use `SplunkRum.instance.session.state.id` instead and handle `null` when there is no session. Rebuild separately compiled integrations that called the removed method.
* `SessionListener.onSessionChanged` now accepts a nullable new ID. With the default `allowBackgroundSessionCreation = true`, the new ID is never null, as before. With `false`, it reports `(null, A)` when A ends without a replacement, `(B, null)` when B starts after a gap, and `(B, A)` when A rotates to B. Update listeners to handle the null case. Java callers need an explicit null check, which the compiler may not require.
* When there is no mobile session, Android WebView JavaScript receives `""` from `getNativeSessionId()` and `undefined` from `getNativeSessionMetadata()`. Both WebView getters read the current session on each call.
* Adding `allowBackgroundSessionCreation` changes the Kotlin-generated `SessionConfiguration` constructor and `copy()` JVM signatures. Rebuild separately compiled integrations that call either method.

### Version 2.5.0 - 2026-12-15

##### Enhancements:
* Added `ignoreURLs` configuration for OkHttp auto and manual instrumentation. Matching requests, including redirect destinations, execute without HTTP spans or SDK-injected trace headers.
* Added the `app.previous_version` resource attribute, which identifies the `app.version` recorded immediately before the current one on the same installation. It is omitted when there is no previous version, such as after a fresh install.

##### Breaking changes:
* **Binary compatibility: OkHttp module configurations**: adding the optional `ignoreURLs` property changes the Kotlin-generated default-argument constructor and `copy()` signatures of `OkHttp3AutoModuleConfiguration` and `OkHttp3ManualModuleConfiguration`. Existing Kotlin and Java constructor calls remain source compatible. Previously compiled Kotlin code that uses constructor defaults, or previously compiled Kotlin or Java code that calls `copy()`, must be rebuilt against this release to avoid `NoSuchMethodError`. Java callers of `copy()` must also pass the new `ignoreURLs` argument when recompiling.

##### Fixes:
* Omit stale SDK installation spans that would inflate a newer session's duration. App Start and install spans from the same session are retained, including when the SDK restores that session.
* Slow and frozen frame counts now use total Android frame duration, including time spent in layout and other rendering stages. Counts can shift after upgrading because they previously used only draw time.
* Reduced SDK installation time by reading the stored anonymous user ID and app installation ID in the background instead of waiting for them during `install`.
* Fixed a single crash from potentially being reported twice.
* Applied `spanInterceptor` to crash spans saved when the app crashes, so the interceptor's changes are included and a crash that the interceptor drops is not reported.
* Fixed a crash (`IllegalArgumentException: No valid session for timestamp`) when Session Replay data started before every known session.

### Version 2.4.0 - 2026-10-13

##### Enhancements:

* Delayed `session.start` dispatch until a span passes `spanInterceptor` or native Session Replay data is produced, preserving the original session ID and start time.
* Refined network telemetry so the initial network state updates attributes without emitting a `network.change` event, while subsequent foreground network transitions emit telemetry. Background network changes continue updating attributes.
* Improved network callback resilience with bounded asynchronous processing and platform-aware carrier and network subtype detection.
* Improved storage initialization and preference persistence.
* Cleaned up application-lifecycle listeners and cached events when instrumentation is disabled or installation is skipped. Limited pre-install caching to ten events.
* Renamed the startup child span from `SplunkRum.initialize` to `SplunkRum.install` and expanded its timing to include more installation work. Update affected queries and filters; reported durations may increase

### Version 2.3.5 - 2026-09-08

##### Enhancements:
* Added a configurable ANR detection threshold through `AnrModuleConfiguration.threshold`, defaulting to 5 seconds
* Reworked ANR detection to measure elapsed time against the threshold, which changes when ANRs are reported

##### Breaking changes:
* **Binary compatibility: `AnrModuleConfiguration`**: adding `threshold` to the primary constructor changes the Kotlin-generated constructor and `copy()` JVM signatures. Applications built entirely from source remain source compatible and need no changes. Separately compiled libraries or wrapper AARs that construct or call `copy()` on `AnrModuleConfiguration` must be rebuilt against this release, otherwise they may throw `NoSuchMethodError` at runtime. Rebuilding is sufficient; no source changes are required.

##### Fixes:
* Fixed a host app crash during SDK startup when the `Choreographer` instance could not be obtained
* Fixed `NoClassDefFoundError` when resolving optional classes by name
* Fixed a single ANR stall being reported repeatedly; one ANR is now reported per stall

### Version 2.3.4 - 2026-08-27

##### Enhancements:
* Removed the OpenTelemetry Android runtime dependency, which also removes the transitively declared `READ_PHONE_STATE` permission
* Reduced SDK initialization work by no longer building the default OpenTelemetry resource separately

##### Fixes:
* Preserved old JobScheduler service entry points so upload jobs scheduled before 2.3.3 remain runnable after upgrading
* Fixed `Server-Timing` header parsing to accept any trace flags value, not just `01`

### Version 2.3.3 - 2026-08-12

##### Enhancements:
* Ported crash reporting, ANR detection, slow rendering, network monitor, and HttpURLConnection instrumentation from upstream opentelemetry-android repository into the SDK

##### Fixes:
* Deferred Compose navigation tracker creation until registration to reduce initialization work and improve compatibility with older AndroidX Navigation versions
* Moved initial network detection to a background thread to reduce main thread work during SDK startup

### Version 2.3.2 - 2026-07-10

##### New features:
* Added explicit-stack error tracking API for custom tracking
* Added interaction preferences

##### Enhancements:
* Ported OkHttp3 auto and manual instrumentation from upstream opentelemetry-android repository into the SDK
* Renamed the `deployment.environment` resource attribute to `deployment.environment.name`
* Remove unused dependency to eliminate vulnerable transitive dependencies on Jackson libraries

##### Fixes:
* Fixed warm and hot `AppStart` spans being skipped after the initial startup

### Version 2.3.0 - 2026-04-22

##### New features:
* **Navigation & Lifecycle Tracking**: Redesigned event based navigation module, tracks Activity and Fragment screen transitions
* **Jetpack Compose Navigation Support**: Added navigation tracking for apps using Jetpack Compose Navigation

##### Enhancements:
* NavHostFragment is now ignored by default in navigation tracking to avoid redundant screen events
* Updated lifecycle module default allowed events to core lifecycle events
* Updated navigation data model
* Enabled StrictMode in the sample application
* Fixed `screen.name` override bug that caused duplicate screen name attributes
* **Screen Name Log Processor**: Added `ScreenNameLogRecordProcessor` to snapshot `screen.name` at log emit time


### Version 2.1.8 - 2026-03-09
* Fixed IllegalStateException when rumAccessToken was missing but endpoint URL existed during OTEL span uploads
* Added SessionMetadata API for custom session metadata
* Exposed native session metadata to Browser RUM bridge
* Track rage taps as frustration events in interactions
* Changed default session replay sampling to 20%
* Refactored RUM constants into global and module-scoped constants
* Bumped lychee link checker versions

### Version 2.1.7 - 2026-02-24
* Changed the upload method to use file reference instead of byte array directly
* Debug log optimization
* Improved Logger integration
* Fixed the agent to preload storage in content provider

### Version 2.1.6 - 2026-02-17
* Implement new Lifecycle Module
* Add guardrail and move logic to background thread

### Version 2.1.5 - 2026-02-10
* Update agents documentation
* Add sampling rate for Session Replay
* Update lychee link checker
* Update ByteBuddy to support AGP 9
* Add Session public callback
* Update Session Replay and build dependencies

### Version 2.1.4 - 2026-01-28
* Add XPath to interactions
* Fix missing automatic navigation detection signals for hybrid apps
* Add agents documentation
* Improve AppStart measurement for React Native support

### Version 2.1.3 - 2026-01-20
* Add Android app state attribute to crash and ANR spans
* Add payload attributes to HTTP spans
* Add android.app.state attribute to crash and ANR spans
* Improve error logging in Gradle Plugin for upload failures
* Update component for custom events and workflows
* Use X-SF-Token header for authorization for ingest URLs
* Application startup time fix
* Fix Global Attributes bug
* Change default tracking mode to ANONYMOUS_TRACKING
* Update Session Replay

### Version 2.1.1 - 2025-11-27
* Implement "first takes all" for duplicate ModuleConfiguration
* Add Logger for Session Replay Data
* Fix UserManager tracking-mode handling and add regression tests

### Version 2.1.0 - 2025-11-19
* Added support for setting EndpointConfiguration after Agent installation
* Added forceEnableOnLowerApi flag to enable runtime support on devices API 21, 22, and 23
* Add app.installation.id attribute to all signals to uniquely identify application installation

### Version 2.0.4 - 2025-11-04
* Fixed Proguard configuration to properly repackage modules and avoid conflicts with other obfuscated libraries.
* Added full support for all FragmentX versions for better Android compatibility.
* Removed desugaring from the agent — it must now be configured at the app level.
* Fixed missing Splunk Info metadata in POM files during publication.

### Version 2.0.3 - 2025-10-22
* Fixed startup with splash screen
* Add callback for new sessions and emit log record event based on that
* Remove desugaring by default
* Cleanup ConfigPublish code
* Fix Mapping File Gradle Plugin does not work with configuration-cache=true
* Update Android MRUM Agent to use standard /v1/logs and /v1/traces
* Modify scriptId to copy sessionId but take only SCRIPT_ID_LENGTH chars

### Version 2.0.2 - 2025-09-25
* Support min SDK version 21
* Update Session Replay to 1.0.23

### Version 2.0.0 - 2025-08-26

This is the GA version of the updated Splunk Android SDK

##### New features:
* Automatic mapping file upload via Gradle plugin:
  - `com.splunk.rum-mapping-file-plugin`

### Version 2.0.0-alpha.1 - 2025-07-14

This is the alpha version of the updated Splunk Android SDK

The SDK has been redesigned to have a modular architecture, where instrumentations can be included based on need

##### New features:
* Automatic network request instrumentation via Gradle plugins:
  - `com.splunk.rum-okhttp3-auto-plugin`
  - `com.splunk.rum-httpurlconnection-auto-plugin`
* Session Replay module integration
* Interaction monitoring
* Enhanced span interception

##### Breaking changes:
* **Minimum requirements updated**: minSDK 21→24, compileSdk 35 required, AGP 8.6.0+ required
* **Package restructure**: Main API classes moved from `com.splunk.rum` to `com.splunk.rum.integration.agent.api` - update your imports
* **Dependency change**: Remove `io.opentelemetry.android:instrumentation` from your project (causes build errors if present)
* **Export protocol**: Zipkin support removed, now uses OTLP (HTTP/protobuf)

##### Removed APIs:
* `enableDiskBuffering()`
* `enableReactNativeSupport()`
* `VolleyTracing` and `VolleyTracingBuilder`
* `updateLocation(@Nullable Location location)`
* `experimentalSetScreenName()`
* `Call.Factory createRumOkHttpCallFactory()`

##### Deprecated APIs
The following APIs remain functional but are deprecated with recommended replacements:
* `SplunkRum.builder()` and `SplunkRumBuilder` APIs
* `StandardAttributes` (moved to new package)
* Legacy global attributes APIs
* Legacy ANR, crash, network monitor and slow rendering configurations
* Legacy custom tracking APIs: `addRumEvent`, `startWorkflow`, `addRumException`

### Version 1.10.0 - 2025-05-22

This is a regular maintenance release

* Fixed duplicate span bug in Crash and ANR Reporting
* Updated some attribute naming around build identifiers for stacktrace symbolication

### Version 1.9.0 - 2025-02-03

This is a regular maintenance release

* Marked APIs, classes, and methods that will be deprecated down the line with the deprecation annotation

### Version 1.8.1 - 2024-12-06

Reducing the version of androidx libraries that enforce API level 35.

### Version 1.8.0 - 2024-12-04

This is a regular maintenance release.

This version depends on these upstream versions:

* opentelemetry-android v0.4.0
* opentelemetry-instrumentation-api [v1.33.6](https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/tag/v1.33.6)
* opentelemetry-sdk [v1.41.0](https://github.com/open-telemetry/opentelemetry-java/releases/tag/v1.41.0)

📈 Enhancements:

* Add ability to support multiple `Server-Timing` HTTP headers ([#1077](https://github.com/signalfx/splunk-otel-android/pull/1077))
* Add unique build identifiers to ANRs, crashes, and slow renders. Note: This enhancement uses experimental attribute names that are subject to change in a future release. ([#1093](https://github.com/signalfx/splunk-otel-android/pull/1093))

### Version 1.7.0 - 2024-08-12

This is a regular maintenance release.

This version depends on these upstream versions:

* opentelemetry-android v0.4.0
* opentelemetry-instrumentation-api v1.33.5
* opentelemetry-sdk v1.41.0

Enhancements:

* Disable console exporter from upstream (#894)

### Version 1.6.0 - 2024-07-10

This is a regular maintenance release.

* Update to OpenTelemetry Java Instrumentation 1.33.4
* Add experimental API to allow manually setting the current screen name. ([#851](https://github.com/signalfx/splunk-otel-android/pull/851))

### Version 1.5.0 - 2024-05-07

This is a regular maintenance release. Due to incompatible changes in upstream, `opentelemetry-android`
has been held at v0.4.0. Expect `splunk-otel-android` to have an alpha of 2.x soon.

This version depends on these upstream versions:
* `opentelemetry-android` v0.4.0
* `opentelemetry-instrumentation-api` v1.33.2
* `opentelemetry-sdk` v1.37.0

Enhancements:

* Add experimental OTLP exporter support ([#788](https://github.com/signalfx/splunk-otel-android/pull/788)).
  Note: OTLP support is incompatible with disk-buffering.

### Version 1.4.0 - 2024-03-06

This regular release follows the upstream `opentelemetry-android` release.

* Upgrade upstream `opentelemetry-android` to 0.4.0.
* Add new incubating API: `SplunkRumBuilder.setHttpSenderCustomizer()` to allow customization
  of the HTTP client used for sending data to Splunk. This can be useful when devices are
  behind a proxy or API gateway (#742).
* Fix AndroidResource blending between Splunk version and upstream. (#757)

## Version 1.3.1 - 2023-12-14

The previous release was mistakenly built against an OpenTelemetry `SNAPSHOT` build.
This remedies that and compiles against the 1.32.0 non-SNAPSHOT bom.

* Compile against OpenTelemetry Java Instrumentation 1.32.0 (no SNAPSHOT).

## Version 1.3.0 - 2023-12-13

This is a standard release following the regular upstream `opentelemetry-android` release.
This version is succeeded by a patch release: Users should use 1.3.1 instead of 1.3.0.

* Update to use upstream `opentelemetry-android` 0.3.0 (#714)
* Reduce unnecessary attempts at directory deletion for disk buffered telemetry (#683)
* Change session sampling strategy to be consistent with other splunk RUM implementations (#698)
* Global attributes and screen attributes are now handled by upstream (#710)
* Network monitoring and network attributes appender now handle by upstream (#713)
* Fix broken url targets in sample app (#715)

## Version 1.2.0 - 2023-10-25

This is the first version of `splunk-otel-android` that is based on the upstream version of
`opentelemetry-android`. Please note that this requires an additional project dependency,
as [documented here](https://help.splunk.com/en/splunk-observability-cloud/manage-data/instrument-front-end-applications/instrument-mobile-and-web-applications-for-splunk-real-user-monitoring-rum/instrument-mobile-applications-for-splunk-rum/instrument-android-applications-for-splunk-rum/splunk-rum-android-agent-versions-below-2.0.0/install-the-android-rum-agent-for-splunk-rum).

* Depend on upstream [opentelemetry-android](https://github.com/open-telemetry/opentelemetry-android) (#640)
* Depend on updated java semantic conventions (#658)
* Feature enhancement: The instrumentation can now be configured to buffer telemetry created when
  your application is launched in the background. This buffered telemetry is sent when the
  app is foregrounded, or dropped when a new app session is started. Thanks to @rezastallone
  for this contribution. (#648)
* Update to opentelemetry-java sdk [1.31.0](https://github.com/open-telemetry/opentelemetry-java/releases/tag/v1.31.0)
* Update to opentelemetry-java-instrumentation [1.31.0](https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/tag/v1.31.0)

## Version 1.1.1

* Fix build to include `.aar` artifact. Please note that this version splits out an
  additional required dependency: `com.splunk:opentelemetry-android-instrumentation`.

## Version 1.1.0

This version had a critical defect which caused the `.aar` to not be published to maven central.
Users should skip over this version and use the patch release 1.1.1 when it is available.

* `splunk.rum.version` attribute has been renamed to `rum.sdk.version` (#524)
* new API: `OpenTelemetryRumBuilder.mergeResource()` to allow merging into resource instead of replacing (#524)
* new API: `SplunkRumBuilder.disableBackgroundTaskReporting(applicationId)` - pass the `applicationId` to this
  method in order to disable instrumentation for background tasks. (#614) (#624)
* OpenTelemetry SDK updated to [1.29.0](https://github.com/open-telemetry/opentelemetry-java/releases/tag/v1.29.0)

## Version 1.0.0

Version 1.0.0 marks the initial _stable_ release of `splunk-otel-android`.

## Version 1.0.0-rc.3

Release candidate for 1.0.0.

* Updated to OpenTelemetry Java v1.21.0 (#421)
* Guard against creating empty spans files when using disk buffering (#407)
* Don't include first frame in draw duration histogram for slow renders (#400)

## Version 1.0.0-rc.2

Release candidate for 1.0.0.

* Updated to OpenTelemetry Java v1.19.0 (#383)
* Fixed a bug where sometimes crash reports were not exported (#368)
* Added runtime details (storage, memory, battery) to crash reports (#369)
* Removed deprecated classes (#372)
* Included activity name in slow and frozen render reports (#373)
* Renamed the `SplunkRumBuilder#disableNetworkMonitorEnabled()` method to
  `SplunkRumBuilder#disableNetworkMonitor()` (#377)
* Added experimental React Native support (React Native lib will be developed and released
  separately) (#381)

## Version 1.0.0-rc.1

Release candidate for 1.0.0.

* Updated to OpenTelemetry Java v1.18.0
* Introduced a `SplunkRumBuilder` class and deprecated `Config` (#342)
* Add mobile carrier info to Span attributes (name/mcc/mnc/icc) (#358)
* Improve thread safety of slow rendering detector (#361)

## Version 0.17.0

* Ignore background application starts when measuring AppStart events (#315)
* Remove the local IP address from span (#327)
* Add `StandardAttributes.APP_BUILD_TYPE` (#328)
* Updated to OpenTelemetry Java v1.17.0 (#335)
* Crash reporting enhancements: capture larger stack traces; in case multiple exceptions happen
  during a crash only treat the first one as the cause (#323)

## Version 0.16.0

* Updated to OpenTelemetry Java v1.15.0 (#303)
* Fix race condition in slow render detection (#304)

## Version 0.15.0

* Updated to OpenTelemetry Java v1.14.0 (#287)

## Version 0.14.0

* Disk caching exporter now retries sending files (#260)
* Add ability to customize `screen.name` attribute with `@RumScreenName` annotation (#261)
* Add ability to limit storage usage for buffered telemetry (#272)
* Add method to check if RUM library has been initialized (#273)
* Add option to sample traces based on session ID (#273)

## Version 0.13.0

* Update RUM property to support GDI spec 1.2 (#198)
* Add `exception.type` and `exception.message` for crash report spans (#200)
* Initial support for Volley HurlStack instrumentation (#209)
* Support for detecting slow and frozen renders, enabled by default (#236)
* Sample app updated to support slow renders (#236)
* Updated to OpenTelemetry Java v1.12.0 (#254)
* Add experimental support of buffering telemetry through storage (#251)
* Consistency improvements to public configuration API (#255)
* Add session timeout after a period of inactivity (#226)
* Numerous dependency upgrades

## Version 0.12.0

* BUGFIX: Initialization events now share the same clock instance.
* The `beaconEndpoint` configuration setting always overrides the `realm` setting.

## Version 0.11.0

* BUGFIX: Fixed another issue that could service if the `ConnectivityManager` threw an exception when queried.
  See the corresponding Android bug: https://issuetracker.google.com/issues/175055271
* ANR spans are now properly marked as ERROR spans.
* Library now targets SDK version 31 (minimum version is still 21)
* The opentelemetry-okhttp-3.0 instrumentation has been updated to version 1.6.2.

## Version 0.10.0

* BUGFIX: Fixed a bug that could crash the application if Android's `ConnectivityManager` threw an
  exception when queried. See the corresponding Android bug: https://issuetracker.google.com/issues/175055271
* Updated OpenTelemetry okhttp instrumentation to v1.6.0.
* Capture attributes related to OkHttp Exceptions in the http client instrumentation.

## Version 0.9.0

* A span is now created when the SessionId changes to link the new session to the old one. The exact
  details of this span will probably change in the future.
* The library has been updated to use OpenTelemetry Java v1.6.0.
* All span string-valued attributes will now be truncated to 2048 characters if they exceed that
  limit.

## Version 0.8.0

* Fixed a `NullPointerException` that sometimes happened during the Network monitor initialization.
* The Zipkin exporter is now lazily initialized in a background thread. This change should greatly speed up the library startup.

## Version 0.7.0

* OpenTelemetry okhttp instrumentation has been updated to version 1.5.3-alpha.
* For okhttp, SplunkRum now exposes a wrapper for your `OkHttpClient` which implements the `Call.Factory`
  interface. This `Call.Factory` will properly manage context propagation with asynchronous http calls.
* The okhttp Interceptor provided by SplunkRum has been deprecated. Please use the `Call.Factory` from now on.
  The `createOkHttpRumInterceptor()` method will be removed in a future release.
* A new class (`com.splunk.rum.StandardAttributes`) has been introduced to provide `AttributeKey`s for
  standard RUM span attributes. Currently this class exposes the `APP_VERSION` attribute.
* The ANR detector and Network monitor will no longer operate when the app has been put in the background.
* A new API on the `Config.Builder` allows redacting of spans or redacting/replacing Span attributes. See
  the new `filterSpans(Consumer<SpanFilterBuilder>)` method and the corresponding `com.splunk.rum.SpanFilterBuilder` class
  for details.
* The `os.type` Span attribute has been changed to 'linux' and `os.name` attribute is now 'Android'.

## Version 0.6.0

* Adds proguard consumer information to assist with proguarded release builds.

## Version 0.5.0

* The initial cold `AppStart` span now starts with the library initialization and continues until the first Activity has been restored.
* Span names now have their capitalization preserved, rather than being lower-cased everywhere.

## Version 0.4.0

* All methods deprecated in v0.3.0 have been removed.
* The span names generated for Activity/Fragment lifecycle events no longer include the
  Activity/Fragment name as a prefix. There is still an attribute which tracks the name.

## Version 0.3.0

* The `com.splunk.rum.Config.Builder` class has been updated.
  * The `beaconUrl(String)` method has been deprecated and replaced with `beaconEndpoint(String)`.
  * A new `realm(String)` method has been added for easier beacon endpoint configuration.
  * The `rumAuthToken(String)` method has been deprecated and replaced with `rumAccessToken(String)`.
  * A new `deploymentEnvironment(String)` method has been added as a helper to set your deployment
    environment value.
* The method for recording exceptions has changed slightly:
  * The method that took a `String name` parameter has been deprecated.
  * New methods have been added that use the exception class name as the name of the Span.
* The `last.screen.name` attribute will only be recorded during detected screen transitions.
* New methods have been added to the `SplunkRum` API to allow updating the "global" attributes that
  are added to every span and event.

## Version 0.2.0

* Instrumentation has been updated to use OpenTelemetry v1.4.1
* ANRs are now detected by the Instrumentation and will be reported as "ANR" spans.
* A new API has been added to track timed RUM "workflows" as OpenTelemetry Span instances.
* The values reported for network types have been updated to match OpenTelemetry semantic
  conventions.
* The SplunkRum class has had a method added to return a no-op implementation of the SplunkRum
  capabilities.
* The SplunkRum initialization span now includes an attribute describing the features that have been
  configured.
* The instrumentation now tracks 3 types of AppStart spans: cold, hot and warm. Note that "hot"
  starts are not tracked for multi-Activity apps, only single-Activity.

## Version 0.1.0

This is the first official beta release of the project.
