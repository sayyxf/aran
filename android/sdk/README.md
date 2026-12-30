# Android SDK jars (not committed)

The Android build uses plain `javac` + `aapt2` + `d8` + `apksigner` and does
not use Gradle or AndroidX. The large Android SDK jars are **not** stored in
this repository; `android/build.sh` auto-detects them from either the
repo-local `sdk/` layout below or a standard Android SDK installation.

## Option A — standard Android SDK (`ANDROID_HOME` / `ANDROID_SDK_ROOT`)

Install:

- Android SDK **Platform 35** (`platforms;android-35`)
- Android SDK **Build-Tools 35.x** (`build-tools;35.0.0` or newer 35.x)

Then `android/build.sh` looks for:

```text
$ANDROID_HOME/platforms/android-35/android.jar
$ANDROID_HOME/build-tools/*/lib/d8.jar
$ANDROID_HOME/build-tools/*/lib/apksigner.jar
```

Make sure `aapt2` (from build-tools or Termux `pkg install aapt2`) and JDK 17
(`javac`, `java`, `jar`, `keytool`) are on `PATH`, plus `zip`, `python3`, and
optionally `node`.

## Option B — repo-local `android/sdk/` layout

This is the layout used when the project was built on Android/Termux:

```text
android/sdk/
├── json.jar                              # org.json 20240303 (JVM tests only)
├── platform-tmp/
│   └── android-35/
│       └── android.jar                   # from SDK Platform 35
└── bt-tmp/
    └── android-15/
        └── lib/
            ├── d8.jar                    # from SDK Build-Tools 35.x
            └── apksigner.jar             # from SDK Build-Tools 35.x
```

- **Platform 35** provides `android.jar` (compile + D8 library classpath).
- **Build-Tools 35.x** provides `lib/d8.jar` and `lib/apksigner.jar`
  (the Linux/macOS launcher scripts may not run on Android aarch64; running
  the jars with `java -cp` / `java -jar` works).
- **org.json** comes from Maven Central:
  `https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar`.
  If `sdk/json.jar` is missing and `curl` is available, `build.sh` downloads it
  automatically.

You can also point at jars explicitly with environment variables:

```bash
ANDROID_JAR=/path/to/android.jar \
D8_JAR=/path/to/d8.jar \
APKSIGNER_JAR=/path/to/apksigner.jar \
JSON_JAR=/path/to/json.jar \
bash build.sh
```

## Licenses

The Android SDK is distributed under the Android Software Development Kit
License Agreement; `org.json` is distributed under its own public-domain/JSON
license. These third-party jars are build tools only and are not part of
Aran's source code or APK runtime dependencies (the APK uses Android's
built-in `org.json`).
