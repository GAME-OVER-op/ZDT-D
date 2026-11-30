# Host checks for pure Kotlin logic

These checks do not require Gradle, an Android SDK, a device, or a network
connection. Run from the repository root with a Kotlin/JVM compiler and Java:

```sh
kotlinc \
  application/app/src/main/java/com/android/zdtd/service/ui/StrategicTextEditorState.kt \
  application/tests/StrategicTextEditorStateTest.kt \
  -include-runtime -d /tmp/zdtd-strategic-editor-test.jar
java -jar /tmp/zdtd-strategic-editor-test.jar
```

This checks the editor's state transitions; it does not render the Compose UI.
