# Pinyin Peek

Point your camera at Chinese text and see the pinyin and English drawn right over the characters.

- **OCR**: ML Kit Chinese text recognition, bundled in the APK; the floating button can use the phone's NPU instead (below)
- **Word splitting**: HanLP, with the dictionary splitting anything it doesn't know
- **Pinyin**: ICU Han-Latin transliterator with tone marks
- **Word meanings**: CC-CEDICT (125K entries), bundled in the APK
- **Whole-passage translation**: ML Kit zh→en (a model of about 30 MB, downloaded once)
- **Saved words**: Room database with accent-insensitive pinyin search
- **Pleco**: opens a word or the whole passage in Pleco, where it can be added to flashcards
- **Hear it again**: a small speaker at the end of the translation and of a tapped word reads that
  line aloud in its own language — Mandarin for the Chinese, English for the English. Tapping is
  the only control; nothing is ever spoken on its own, and a phone with no voice for a language
  stays silent rather than offering a setting.
- **Both languages while it reads**: until the translation lands, the bar shows the Chinese being
  translated with a small "Translating…" beside it, so the two languages are never one line apart.

## Doctrine

These are rules for the app. A change that breaks one needs a deliberate decision, not an accident.

1. **No engine setting.** The engines answer different questions, so the user gets all of them
   at once: pinyin and a short meaning on each word, every dictionary reading when a word is
   tapped, and the translation of the whole passage in the bottom bar.
2. **Models come from the APK first, then download, into permanent storage.** When the build
   had the translation pack (below), it travels in the APK and `LocalTranslationPack` copies it
   into ML Kit's own directory on first launch, so nothing is downloaded and reading works with
   no network at all. Without it the pack downloads on the app's first launch, before any photo
   is taken, over any connection, and retries until it succeeds. ML Kit keeps it in the app's
   `no_backup` directory, never the cache: it survives updates and is removed only by
   uninstalling or clearing the app's data. Android doesn't let an app run at install time, so
   first launch is the earliest it can land. With neither, labels fall back to dictionary
   glosses and pinyin, and the floating menu says which of the three is live.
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
10. **Pictures need no permission.** They come through Android's photo picker or another app's share
    menu, so the app never asks to see the photo library, and they work without the camera permission.
11. **Live labels stay put.** Each block of text on the screen is watched on its own. Its labels go
    only when that block changes, and only that part is read again, so a moving picture elsewhere
    costs nothing. A screen that merely slides a few pixels, as some apps do to spare an OLED
    panel, is not a change and is never read again.
    After a scroll the labels are moved to where their text went, and only what came into view is read.

Model handling lives in `translation/Models.kt`; camera discovery in `camera/Lenses.kt`;
the repeated readings and filters in `ocr/Rescan.kt`; opening pictures in `camera/Photos.kt`;
what live mode keeps and reads again in `floating/LiveAreas.kt`, `floating/Picture.kt` and `floating/Scroll.kt`.

## The translation pack on your machine (build notes)

The ML Kit zh→en pack is ~43 MB of model data and **never goes into git**. It lives at
`models/mlkit-translate/en_zh/`, which `.gitignore` matches; when it is there the build copies
it into the APK as `assets/mlkit-models/en_zh/`, and when it isn't the build is a normal build
(the app then downloads the model, or falls back to dictionary glosses).

**Keep a copy of it between builds and checkouts.** ML Kit otherwise downloads it again after
every install that cleared app data, which is 43 MB and several minutes each time — and on a
China network Google's model endpoint is unreachable, so a dev without the pack sees dictionary
glosses instead of real translation. The menu in the floating window says which source is live.

Save it off any device that already has it (a debug build, so `run-as` works):

```bash
adb -s <serial> exec-out run-as com.pinyinpeek tar -cf - \
  -C no_backup/com.google.mlkit.translate.models en_zh > en_zh.tar
```

Restore it into the gitignored path in this checkout:

```bash
mkdir -p models/mlkit-translate
tar -xf en_zh.tar -C models/mlkit-translate
find models/mlkit-translate/en_zh -type f | wc -l    # 35 files, ~43 MB
```

That is all: the next `./gradlew assembleDebug` packages it and
`verifyTranslatePack<variant>` fails the build if the APK ends up without it. `git status`
stays clean either way.

## Reading on the NPU (build notes)

On a Snapdragon 8 Elite Gen 5 (SM8850) the OCR button's card offers **Prefer the NPU**, off by
default. The floating button then reads the screen with PP-OCRv5 mobile on the NPU, and with the
engine chosen above it whenever the NPU can't: while it gets ready (about 45 s the first time,
under a second after that), when its files are damaged, or after the app has closed twice during
NPU work. The camera and photos stay on ML Kit, which can follow tilted and vertical text.

The models (23 MB) never go into git. `scripts/npu-models/make.sh` fetches and converts them into
`models/npu/ppocr/`; without them the build works and doesn't offer the switch. With them and the
NPU libraries the APK grows by about 65 MB.

Measured on an Oppo Find N6 on seven made-up pages, medians of 10: 60-110 ms a page against
118-225 ms for ML Kit (1.6-2.5 times as fast), 99.7% of characters found against 96.3%, and
characters placed about 2.7 times closer to where they are.

## Speed

While the photo screen re-reads a selection, `Boost` asks Android for higher clock speeds
(a performance hint session, Android 12 and later). It is closed the moment the readings are in,
so nothing is held while the app rests or Live watches a still screen.
`ocr/OcrBench.kt` times reading with and without it.

## Build and install

Needs the Android SDK and JDK 21 (Gradle 8.14 fails on JDK 27). From the repository root:

```bash
scripts/install.sh            # or: scripts/install.sh <adb-serial>
scripts/install.sh --release  # for using the app: photo filters run about 20 times as fast
```

To build only:

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
./gradlew assembleDebug
```

GitHub also builds the APK on every push, to any branch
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
