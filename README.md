# Pinyin Peek

Point your camera at Chinese text and see the pinyin and English drawn right over the characters.

- **OCR**: ML Kit Chinese text recognition, bundled in the APK
- **Word splitting**: HanLP, with the dictionary splitting anything it doesn't know
- **Pinyin**: ICU Han-Latin transliterator with tone marks
- **Word meanings**: CC-CEDICT (125K entries), bundled in the APK
- **Whole-passage translation**: ML Kit zh→en (a model of about 30 MB, downloaded once)
- **Saved words**: Room database with accent-insensitive pinyin search
- **Pleco**: opens a word or the whole passage in Pleco, where it can be added to flashcards

## Doctrine

These are rules for the app. A change that breaks one needs a deliberate decision, not an accident.

1. **No engine setting.** The engines answer different questions, so the user gets all of them
   at once: pinyin and a short meaning on each word, every dictionary reading when a word is
   tapped, and the translation of the whole passage in the bottom bar.
2. **Models download themselves, into permanent storage.** The translation model starts
   downloading on the app's first launch, before any photo is taken, over any connection, and
   retries until it succeeds. ML Kit keeps it in the app's `no_backup` directory, never the
   cache: it survives updates and is removed only by uninstalling or clearing the app's data.
   Android doesn't let an app run at install time, so first launch is the earliest it can start.
3. **Every update prewarms.** After an update, `AppUpdatedReceiver` checks that the model is
   present, downloads it if not, and runs every engine once. Install with `scripts/install.sh`,
   which doesn't finish until the app reports `models: ready`.
4. **Every launch warms up too.** Warm engines live in memory and are lost when Android stops
   the app, so `PinyinPeekApp` runs the translator, OCR, word splitter, pinyin and dictionary
   once at each start.
5. **Reading stays on the phone.** Photos and text are never uploaded for processing. The model
   download is the only network access reading needs. Everything except the whole-passage
   translation works before that download finishes.
6. **Every camera is available.** The picker lists each lens the phone lets apps open. Some
   phones reserve individual sensors for the system (the Find N6 does this with its two front
   sensors), and those can't be listed.
7. **Coming back means the camera.** Returning from another app always starts at the camera,
   with a thumbnail in the top-left corner that goes back to the last screen. Folding the phone
   or turning the screen off doesn't count as leaving.
   The phone doesn't go to sleep while the camera or a photo is showing.
8. **Never trust a single reading.** Text recognition is sensitive to framing, size, angle and
   contrast. Every selection is shown after one pass, then read again in several filtered ways,
   and the most believable reading wins. "Next reading" steps through the others.
9. **The user can level the text.** Two fingers turn the photo as well as zooming it, and the
   recogniser gets the selection exactly as it is turned on screen.

Model handling lives in `translation/Models.kt`; camera discovery in `camera/Lenses.kt`;
the repeated readings and filters in `ocr/Rescan.kt`.

## Build and install

Needs the Android SDK and JDK 21 (Gradle 8.14 fails on JDK 27). From the repository root:

```bash
scripts/install.sh            # or: scripts/install.sh <adb-serial>
```

To build only:

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
./gradlew assembleDebug
```

GitHub also builds the APK for every pull request and every push to `main`
(`.github/workflows/build-apk.yml`). Download `pinyin-peek-debug-apk` from the run's page under
Actions. Android only installs it over an existing copy if both were signed with the same key:
save your `~/.android/debug.keystore`, base64-encoded, as the repository secret
`DEBUG_KEYSTORE_BASE64`. Without it, uninstall the app first, which deletes saved words.

## Stack

- Kotlin + Jetpack Compose + CameraX
- ML Kit: text-recognition-chinese + translate
- HanLP portable, CC-CEDICT, ICU transliterator
- Room (SQLite) for saved words
- WorkManager for model download retries
