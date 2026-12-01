# Host checks for pure Kotlin logic

These checks do not require Gradle, an Android SDK, a device, or a network
connection. Run from the repository root with a Kotlin/JVM compiler and Java:

```bash
kotlinc \
  application/app/src/main/java/com/android/zdtd/service/ui/StrategicTextEditorState.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/AdaptiveActionFit.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/ControlLayoutPolicy.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/SetupLayoutPolicy.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/LocalLogTail.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/SubscriptionNodesRequests.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/t2s/DownloadLimitInput.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/t2s/SpeedChartWindow.kt \
  application/tests/*Test.kt \
  -include-runtime -d /tmp/zdtd-host-checks.jar
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.StrategicTextEditorStateTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.AdaptiveActionFitTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.ControlLayoutPolicyTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.SetupLayoutPolicyTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.LocalLogTailTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.SubscriptionNodesRequestsTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.t2s.DownloadLimitInputTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.t2s.SpeedChartWindowTestKt
```

These check the editor state, responsive action and window policies, local
log-tail reads, subscription request ordering, limit input, and speed chart data window. They do not render
the Compose UI or exercise Android lifecycle events.

`root-navigation/RootAppsRouteSaverTest.kt` is a separate JVM check for the
root route saver. Compile it together with `ZdtdApp.kt` against the root app's
Android and Compose dependencies, then run
`com.android.zdtd.service.ui.RootAppsRouteSaverTestKt` with the Compose saveable
runtime. It verifies the saved representation, not Android activity recreation.

`nonroot-navigation/NonRootPageSaverTest.kt` checks the analogous non-root
routes. Compile it with `NonRootPage.kt`, `NavModels.kt`, the VPS models and the
Compose saveable runtime, then run `com.android.zdtd.service.ui.NonRootPageSaverTestKt`.

For the non-root VPN selection and consent flow, compile
`nonroot-start/NonRootVpnStartPolicyTest.kt` with `NonRootVpnStartPolicy.kt`
against compiled `nonrootRelease` Kotlin classes and run
`com.android.zdtd.service.NonRootVpnStartPolicyTestKt` with those classes on
the classpath. The test checks selection, consent ordering and the launch
gate, not Android's permission activity or Quick Settings delivery.

`nonroot-start/NonRootVpnLifecycleTest.kt` uses virtual time and a fake native
runtime for Start/Stop ordering, delayed startup failures and service recreation.
Compile it with `NonRootVpnLifecycle.kt` from the non-root sources and
`NonRootVpnRuntime.kt` from the common sources using matching coroutines
core/test JARs. Run `com.android.zdtd.service.NonRootVpnLifecycleTestKt`.

With the same dependencies, add `NonRootVpnHealth.kt` and compile/run
`nonroot-start/NonRootVpnHealthTest.kt` (`com.android.zdtd.service.NonRootVpnHealthTestKt`).
It uses local `sh` children to simulate Direct backend exit alongside a fake HEV
and tests that an intentional Stop does not report a backend failure.

For cancellation during Opera proxy preparation, compile
`nonroot-start/opera-api-proxy/NonRootOperaApiProxyResolverTest.kt` with
`NonRootOperaApiProxyResolver.kt`, `kotlinx-coroutines-core-jvm`, and the
compiled app classpath (for `BoundedLogWriter`). Run
`com.android.zdtd.service.NonRootOperaApiProxyResolverTestKt`. File reads,
downloads and candidate checks are substituted; no network is contacted.

For local list import, compile
`nonroot-start/opera-api-proxy/NonRootOperaApiProxyImportTest.kt` with
`NonRootOperaApiProxyImport.kt` and the same coroutines core JAR. Run
`com.android.zdtd.service.NonRootOperaApiProxyImportTestKt`. This checks file
copying and cancellation on a worker thread, publication only after the copy
closes, the 1 MiB limit, and preservation of the previous list after rejection.

For the strategic document picker, compile
`strategic-upload/StrategicFileUploadTest.kt` with `io/StrategicFileUpload.kt`
from the app sources and `kotlinx-coroutines-core-jvm`. Run
`com.android.zdtd.service.io.StrategicFileUploadTestKt`. Fake document streams
and upload callbacks check worker-thread reads, the binary size boundary,
error and retry, and temporary file ownership before and during a cancelled
upload. This does not launch Android's picker or contact the daemon.

For external text encodings, compile `external-text/ExternalTextImportTest.kt`
with `io/ExternalTextImport.kt` and the SDK's `android.jar` on the compiler
classpath. Run `com.android.zdtd.service.io.ExternalTextImportTestKt`. The test
uses only the JVM decoder, checking BOM-less UTF-16 in both byte orders,
explicit BOMs, CP1251, line endings, and rejected NUL/control characters.

For the OpenVPN and AmneziaWG config editor, compile
`vpn-config/VpnConfigWritesTest.kt` with `ui/VpnConfigWrites.kt` and matching
coroutines core/test JARs. Run `com.android.zdtd.service.ui.VpnConfigWritesTestKt`.
This exercises rejection, cancellation, delayed acknowledgements, write order,
and undo without a device or a daemon. Compile `vpn-config/VpnConfigDocumentTest.kt`
with `io/VpnConfigDocument.kt`, `io/ExternalTextImport.kt`, coroutines core, and
the SDK's `android.jar`. Run `com.android.zdtd.service.io.VpnConfigDocumentTestKt`
to check staging/transport on IO and temporary file cleanup on rejection or cancellation.

On Linux, compile `backup-import/BackupImportPublishTest.kt` with
`io/BackupImportPublish.kt` and run
`com.android.zdtd.service.io.BackupImportPublishTestKt`. It runs the generated
shell script in disposable directories without root, using real or simulated
copy and rename commands. It checks that failures and skipped renames do not
report success, existing backups are left intact, and a successful import
publishes exactly the staged payload and cleans up. It does not run archive
validation, restoration, or Android's storage layer.

Compile `app-list-move/AppListMoveTest.kt` with `io/AppListMove.kt` and run
`com.android.zdtd.service.io.AppListMoveTestKt`. An in-memory API checks failed
source reads, partial writes and retry, missing acknowledgements, and guarded
restoration without overwriting unrelated edits or restoring packages already
in the target. It does not exercise the daemon or Android's app picker.

`app-update/ApkUpdateBannerTest.kt` is a JVM check for APK banner visibility.
Compile it with `AppUpdate.kt` against the compiled root app (`ApiModels` and
`BuildConfig`), then run `com.android.zdtd.service.ApkUpdateBannerTestKt`.

Compile `mihomo/MihomoYamlDraftTest.kt` with `ui/MihomoYamlDraft.kt` from the
app sources, then run `com.android.zdtd.service.ui.MihomoYamlDraftTestKt`.
It checks the draft and saved baseline after a delayed callback, not the
ordering of multiple writes to the daemon.

For ordering, compile `mihomo/MihomoYamlWritesTest.kt` with
`ui/MihomoYamlDraft.kt`, `ui/MihomoYamlSections.kt`, and `ui/MihomoYamlWrites.kt`
from the app sources. Run `com.android.zdtd.service.ui.MihomoYamlWritesTestKt`.
Include the coroutines core JAR. The fake daemon covers concurrent submissions
from different sections, failed writes and retries, stale full documents, and
preservation of raw drafts.

Add `mihomo/MihomoYamlReopenTest.kt` and matching coroutines test/core JARs and
run `com.android.zdtd.service.ui.MihomoYamlReopenTestKt`. It simulates committed
writes with delayed acknowledgements, closing/reopening a profile, and a failed
read followed by a retry. It does not exercise Compose navigation or the daemon.

Compile `mihomo/MihomoYamlListDraftTest.kt` with `ui/MihomoYamlListDraft.kt`
and run `com.android.zdtd.service.ui.MihomoYamlListDraftTestKt`. It checks
that rendering a section is not an edit, an older acknowledgement cannot
replace a newer list, and provider lists have independent autosave decisions.

On Linux, `diagnostics/DpiProcessLifetimeTest.kt` exercises EOF and cancellation
using local `sh` and `cat` children, without root or network. Set `COROUTINES_JAR`
to the local `kotlinx-coroutines-core-jvm` JAR:

```bash
kotlinc -classpath "$COROUTINES_JAR" \
  application/app/src/main/java/com/android/zdtd/service/diagnostics/dpi/DpiProcessLifetime.kt \
  application/tests/diagnostics/DpiProcessLifetimeTest.kt \
  -include-runtime -d /tmp/zdtd-dpi-check.jar
java -cp "/tmp/zdtd-dpi-check.jar:$COROUTINES_JAR" com.android.zdtd.service.diagnostics.dpi.DpiProcessLifetimeTestKt
```

With the same coroutines JAR, compile `diagnostics/TgWsStartupDeadlineTest.kt`
with `application/app/src/nonroot/java/com/android/zdtd/service/TgWsStartupDeadline.kt`
and run `com.android.zdtd.service.TgWsStartupDeadlineTestKt`. This checks local
startup expiry versus external cancellation, not Android binder callbacks.

`diagnostics/T2sPanelLifetimeTest.kt` simulates AndroidX lifecycle events with
virtual time. Compile it with `ui/t2s/T2sPanelLifetime.kt` from the app sources
and use the AndroidX lifecycle runtime (`classes.jar` from the AAR),
`lifecycle-common-jvm`, `collection-jvm`, and matching coroutines core/test
JARs on the classpath. Run
`com.android.zdtd.service.ui.t2s.T2sPanelLifetimeTestKt`.

With the same lifecycle and coroutines dependencies, compile
`diagnostics/ScreenPollingTest.kt` with `ui/ScreenPolling.kt` and run
`com.android.zdtd.service.ui.ScreenPollingTestKt` for Construction Studio's
polling cadence, lifecycle cancellation and the finite subscription status poll.
