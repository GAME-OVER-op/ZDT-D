# Host checks for pure Kotlin logic

These checks do not require Gradle, an Android SDK, a device, or a network
connection. Run from the repository root with a Kotlin/JVM compiler and Java:

```sh
kotlinc \
  application/app/src/main/java/com/android/zdtd/service/ui/StrategicTextEditorState.kt \
  application/app/src/main/java/com/android/zdtd/service/ui/t2s/SpeedChartWindow.kt \
  application/tests/*Test.kt \
  -include-runtime -d /tmp/zdtd-host-checks.jar
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.StrategicTextEditorStateTestKt
java -cp /tmp/zdtd-host-checks.jar com.android.zdtd.service.ui.t2s.SpeedChartWindowTestKt
```

These check editor state transitions and the speed chart's data window; they do
not render the Compose UI.
