# DocuSnap Native (`edzone`) — v4.1.0

## Download APK
- **[Download DocuSnap-native.apk (Direct)](https://github.com/Edzone29/DocuSnap/releases/latest/download/DocuSnap-native.apk)**
- **[All Releases](https://github.com/Edzone29/DocuSnap/releases/latest)**

*(Tap the direct link on your phone to download and install — no unzipping needed!)*

---

100% offline **Kotlin + Jetpack Compose** Android document scanner and multi-format converter built with **Google ML Kit Text Recognition** (bundled on-device model), **ML Kit Document Scanner**, and pure-Kotlin OOXML exporters.

## 4 Clean Pages
1. **Scan:** Multi-page camera scanner with auto corner crop, perspective flatten, shadow whitening, *Logos / Signatures / Force table* toggles, *Save letterhead*, and Print.
2. **Convert:** Dedicated file converter — upload **JPG/PNG**, **PDF**, **Word (`.docx`)**, or **Excel (`.xlsx`)** (supports batch convert!), preview before saving, pick target format from the **Output Format Dropdown**, then **Convert**, **Open**, **Share**, or **Print**.
3. **History:** Search, reopen in Convert, multi-select batch export/share, print, or delete.
4. **Settings:** Configurable **`edzone`** watermark, reusable school/office letterhead preset, light/dark theme, and storage management.

## Supported Output Formats
- **Word (`.docx`)** — real OOXML with embedded logos, signatures, bullets, tables, and `edzone` footer
- **Excel (`.xlsx`)** — real OOXML workbook (one sheet per page), styled banner/headers, borders, and numeric detection
- **PDF (`.pdf`)** — native `PdfDocument` mirroring layout with diagonal `edzone` watermark
- **CSV (`.csv`)**, **HTML (`.html`)**, **TXT (`.txt`)**

## Build Automatically via GitHub Actions
Every push to `main` runs **Build DocuSnap Native APK**, which builds the signed APK and updates both **Releases (`latest`)** and **Actions → Artifacts**.

*(The previous WebView prototype is preserved in `legacy-web/`.)*
