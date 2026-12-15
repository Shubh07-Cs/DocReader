<div align="center">

<img src="docs/logo.png" alt="DocReader logo" width="128" height="128">

# DocReader

**One Android app for all your documents.**
PDF, Word, Excel, PowerPoint, e-books, comics, text and more, opened on your device.

[![Latest release](https://img.shields.io/github/v/release/Shubh07-Cs/DocReader?label=release&color=1A56DB)](https://github.com/Shubh07-Cs/DocReader/releases/latest)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)](#install)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License: AGPL v3](https://img.shields.io/badge/license-AGPL--3.0-blue)](#license)

[Install](#install) · [Features](#features) · [Supported formats](#supported-formats) · [Build](#build-from-source) · [Roadmap](#roadmap)

</div>

---

## Why DocReader?

Most phones need a different app for every file type: one for PDFs, another for Word, another for spreadsheets. DocReader opens all of them in a single, fast, clean app, with no account and no cloud upload. Your files are read on your device.

## Install

1. Open the [**Releases**](https://github.com/Shubh07-Cs/DocReader/releases/latest) page.
2. Download the APK for your phone. **Most modern phones need `arm64-v8a`.**
3. Open the file and allow "Install unknown apps" if Android asks.

| APK | For |
|---|---|
| `arm64-v8a` | Almost all phones made in the last several years |
| `armeabi-v7a` | Older 32-bit phones |
| `x86_64` / `x86` | Emulators and some Chromebooks |

**Requires Android 8.0 (API 26) or newer.**

The app checks GitHub for new versions. You can also check by hand from **⋮ → About → Check for updates**.

## Features

### Home
- **Finds your documents** automatically, or import files yourself.
- **Search** by name, and **filter** by type with colour-coded chips.
- **Continue reading** card that takes you back to your last page.
- **Recent** and **Bookmarks** tabs, **list or grid** view, and sorting by date, name or size.
- **Light and dark** themes.
- **Open with**: choose DocReader from your file manager, browser or email.

### PDF
- Fast, sharp rendering with smooth zoom and a draggable fast scroller.
- **Select and copy text**, and **search** with highlighted matches.
- **Table of contents**, page thumbnails and page bookmarks.
- **Highlight, underline, strike through and add notes**. They are saved into the PDF itself.
- **Dark mode** for the page background, plus an optional **Dark pages** mode for scanned or white pages.
- **OCR on demand**: tap to recognise text in a scanned page (English and Hindi).
- Swipe or scroll reading, full screen, and print.

### Word
- Rich layout: styles, lists, tables, headers, footers, images and links.
- **Charts and SmartArt** are drawn, not shown as placeholders.
- Works with modern `.docx` and older `.doc` files, including password-protected ones.

### PowerPoint
- Slide-by-slide view, scroll view and a full-screen **Present** mode.
- Slide thumbnails, speaker notes and slide numbers.
- Themes, backgrounds, gradients, shapes, tables, charts and SmartArt.
- Works with `.pptx` and older `.ppt` files.

### Excel and CSV
- Handles **large files**: rows are streamed to disk, not loaded all at once.
- Frozen rows and columns, merged cells, sheet tabs, zoom and fling scrolling.
- Number, date and currency formats shown the way the spreadsheet shows them.
- Charts, search across all sheets, and copy of cell contents.

### E-books, comics and text
- **EPUB** and **CBZ** reading with adjustable text size.
- **Text, Markdown, RTF, JSON, XML and log files** with proper formatting and colours.
- **OpenDocument** files (`.odt`, `.ods`, `.odp`).

## Supported formats

| Type | Extensions |
|---|---|
| PDF | `.pdf` |
| Word | `.doc` `.docx` `.docm` `.dot` `.dotx` `.odt` `.ott` |
| Excel | `.xls` `.xlsx` `.xlsm` `.xlt` `.xltx` `.csv` `.tsv` `.ods` `.ots` |
| PowerPoint | `.ppt` `.pptx` `.pps` `.ppsx` `.pot` `.potx` `.odp` `.otp` |
| E-books and comics | `.epub` `.cbz` `.cbr` |
| Text | `.txt` `.md` `.rtf` `.json` `.xml` `.html` `.log` `.ini` `.yaml` `.yml` `.conf` |

**Not supported yet:** MOBI / AZW3, DjVu, XPS and FB2. See the [roadmap](FUTURE_FEATURES.md).

DocReader identifies files by their content, not only their extension, so files with the wrong name or sent as "unknown type" still open.

## Privacy

- Documents are opened and processed **on your device**. Nothing is uploaded.
- There are no accounts and no tracking.
- The only network request is the update check, which reads a small `update.json` file from this repository.
- OCR runs on the device through Google ML Kit.

## Build from source

**Requirements:** Android Studio (recent version) or JDK 17, and the Android SDK 35.

```bash
git clone https://github.com/Shubh07-Cs/DocReader.git
cd DocReader
./gradlew :app:assembleDebug
```

The debug APK appears in `app/build/outputs/apk/debug/`.

MuPDF is downloaded from Artifex's own Maven server, which is already set up in `settings.gradle.kts`.

You can also build without a local setup: every push runs the **Build Test APK** workflow on GitHub Actions and attaches the APK to the run.

## Project layout

```
app/src/main/java/com/example/docreader/
├── MainActivity.kt          Entry point and "Open with" handling
├── data/                    File scanning, type detection, Room database
├── ui/                      Home, Reader and About screens
├── utils/                   Update checker
└── reader/
    ├── ReaderManager.kt     Picks the right reader for each file
    ├── mupdf/               PDF, EPUB and CBZ viewer (MuPDF)
    ├── word/                Word to HTML renderer
    ├── slides/              PowerPoint renderer and presenter
    ├── sheets/              Spreadsheet grid and file readers
    ├── odf/                 OpenDocument converters
    └── TextReaderEngine.kt  Text, Markdown, RTF, JSON and XML
```

## Built with

| Area | Library |
|---|---|
| Language and UI | Kotlin, Material 3, ViewBinding, Navigation |
| PDF, EPUB, CBZ | [MuPDF](https://mupdf.com) |
| Office files | [Apache POI](https://poi.apache.org) |
| Markdown | [Markwon](https://noties.io/Markwon/) |
| OCR | Google ML Kit text recognition |
| Comics (RAR) | Junrar, PhotoView |
| Storage | Room |

## Releasing a new version

1. In `app/build.gradle.kts`, raise `versionCode` by 1 and set `versionName`.
2. In `update.json`, set the same `versionCode` and `versionName`, the `downloadUrl` for the new tag, and the `changeLog`.
3. Push to `main` and wait for the build to pass.
4. Create and push a tag:
   ```bash
   git tag v1.0
   git push origin v1.0
   ```

The **Build and Publish Android Release** workflow then builds the signed APKs and publishes the release, using `changeLog` as the release notes. It stops with a clear message if the tag and `versionName` do not match.

Signing uses four repository secrets: `KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. Always use the same keystore, or phones cannot update over the old version.

## Roadmap

Planned work is tracked in [FUTURE_FEATURES.md](FUTURE_FEATURES.md): PDF forms and signatures, spreadsheet range selection, MOBI support, PowerPoint animations and more.

Found a bug or want a feature? [Open an issue](https://github.com/Shubh07-Cs/DocReader/issues).

## License

DocReader uses MuPDF, which is licensed under the **GNU AGPL v3**, so DocReader is distributed under the **AGPL-3.0** as well. The full source code is in this repository.

Other libraries keep their own licences (Apache 2.0 for Apache POI, Markwon and PhotoView). The full list is in the app under **About → Open-source licences**.

## Author

Made by **Shubham Kumar Rai** ([@Shubh07-Cs](https://github.com/Shubh07-Cs)).

If DocReader is useful to you, a ⭐ on the repository helps a lot.
