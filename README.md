# DocuSnap Native (`edzone`) — v4.0.0

100% offline **Kotlin + Jetpack Compose** Android document scanner and exact-replica converter built with **Google ML Kit Text Recognition** (bundled on-device model), **ML Kit Document Scanner**, and pure-Kotlin OOXML exporters.

## Features
- **Multi-Page Scanning & File Import:** Auto corner crop, perspective flatten, shadow cleanup, gallery multi-image picker, and PDF page import (`PdfRenderer`).
- **Offline ML Kit OCR & Region Extraction:** Automatically extracts left/right letterhead logos (transparent PNG), ink signatures above signature lines, centered headings, bullets/numbered lists, and multi-column tables.
- **True Native File Exports (no HTML hacks):**
  - **Word (`.docx`)** — real OOXML with embedded logos, signatures, bullets, tables, multi-page breaks, and `edzone` watermark footer
  - **Excel (`.xlsx`)** — real OOXML workbook (one sheet per page), styled banner/headers, borders, numeric detection, and `edzone` watermark
  - **PDF (`.pdf`)** — native `PdfDocument` mirroring layout with diagonal `edzone` watermark
  - **CSV (`.csv`)**, **HTML (`.html`)**, **TXT (`.txt`)**
- **Smart Auto File Naming:** Names files automatically from detected headings/types + date.
- **Before/After Check Screen:** Toggle *Show photo*, *Logos*, *Signatures*, *Force table*, and *Save letterhead* per page before exporting.
- **Reusable Letterhead Preset:** Save school/office seals & header once and reuse across future scans.
- **Direct Print & Batch Export/Share:** Print straight from Android `PrintManager`; multi-select History to batch export or share via `FileProvider`.
- **Direct Downloads Saving:** Commits straight to `Downloads/` with an **Open** button.

## Build the Signed APK Automatically via GitHub Actions
1. Create a new empty repository on GitHub (e.g., `docusnap-native`).
2. Push this folder:
   ```bash
   git init
   git add .
   git commit -m "DocuSnap Native v4.0.0"
   git branch -M main
   git remote add origin https://github.com/<YOU>/<REPO>.git
   git push -u origin main
   ```
3. Open **Actions → Build DocuSnap Native APK → Artifacts** and download **`DocuSnap-native.apk`**.

*(The previous WebView prototype is preserved in `legacy-web/`.)*
