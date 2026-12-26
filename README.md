# Aether SAGA - journeys through endless stories

<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="Aether SAGA Logo" width="110" height="110" />
</p>

<p align="center">
  <strong>Ultra-lightweight (~4.1 MB incl. 10-Language UI &amp; 10 Illustrated Guides), zero-dependency e-book, PDF, Office (DOCX/ODT/HTML), FB2 &amp; comic reader engineered for E-Ink devices and Android — with 10 native languages, Vertical Text (Tategaki), 2-page manga/PDF spread (RTL/LTR), PDF text search, USB-C DAC &amp; remote TTS + sleep timer, Vocabulary Builder (Anki), Watch Folder, Book Rating/Review, Chapter Ticks, OPDS 1.2, Obsidian export, StarDict &amp; Google Drive/WebDAV sync.</strong><br>
  <em>"Aether SAGA, journeys through endless stories"</em>
</p>

<p align="center">
  <a href="./README_ko.md">🇰🇷 한국어 설명서 (Korean)</a> •
  <a href="./RELEASE_NOTES.md">Release Notes (v2.9)</a> •
  <a href="./ARCHITECTURE.md">Architecture Spec</a> •
  <a href="./FUNCTION.md">Functional Spec</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-2.9-blue.svg" alt="Version 2.9" />
  <img src="https://img.shields.io/badge/platform-Android%208.0%2B%20(API%2026%2B)-green.svg" alt="Platform" />
  <img src="https://img.shields.io/badge/APK%20Size-~4.1%20MB%20(10--Lang%20UI%20%2B%2010%20Guides)-success.svg" alt="APK Size" />
  <img src="https://img.shields.io/badge/Languages-10%20(KO%20%2B%20DE%2FEN%2FES%2FFR%2FIT%2FJA%2FPT%2FZH)-purple.svg" alt="10 Languages" />
  <img src="https://img.shields.io/badge/Dependencies-Zero%20Heavy%20Libs-orange.svg" alt="Dependencies" />
  <img src="https://img.shields.io/badge/license-Apache%202.0-lightgrey.svg" alt="License" />
</p>

<p align="center">
  <img src="docs/images/aether_saga_showcase.jpg" alt="Aether SAGA Feature Showcase — E-Ink & OLED Reader" width="100%" />
</p>

<p align="center">
  🏷️ <strong>Topics & Keywords:</strong>
  <code>ebook</code> • <code>e-book</code> • <code>e-ink</code> • <code>reader</code> • <code>viewer</code> • <code>epub</code> • <code>pdf</code> • <code>cbz</code> • <code>docx</code> • <code>opds</code> • <code>obsidian</code> • <code>stardict</code> • <code>webdav</code> • <code>foldable</code>
</p>

---

## 📖 Overview

**Aether SAGA** is an ultra-lightweight (~4.1 MB including 10-language UI packs, 10 illustrated Official User Guide EPUBs, FB2 SAX parser & Vertical Text engine), battery-efficient Android reader engineered specifically for **E-Ink devices** (monochrome & color e-paper) as well as modern **Android smartphones, tablets, and foldables/clamshells**.

Adhering to a strict **Zero Heavy Library Policy** (no Jetpack Compose, no Glide/Coil, no Retrofit/OkHttp, no AppCompat, no WebView/MuPDF), Aether SAGA delivers lightning-fast cold startups, pro-grade **PDF auto-crop / half-split / 2-column slicing & text-layer search/copy**, **CBZ `BitmapRegionDecoder` spread splitting**, **EPUB native Canvas tables, code/quote blocks & single-tap inline footnotes**, **zero-dependency DOCX/ODT/HTML support**, an **offline StarDict dictionary**, **E-Ink zero-drag cross-page sentence selection**, **Google Drive auto-save & WebDAV 3-way highlight merging**, and live fold/unfold responsive repagination.

> [!IMPORTANT]
> ### ⚠️ Gemini AI Features Status: BETA PREVIEW
> **All Gemini AI features (In-App Live Chat, 1080p Discussion Cards, Cross-Book Serendipity Insights) are currently in BETA (Beta Preview).**
> - **Exclusively for LCD/OLED Devices (Smartphones, Tablets, Foldables):** Users can optionally activate these features by entering their personal free Google Gemini API key.
> - **100% Deactivated & Completely Hidden on E-Ink Hardware:** To ensure maximum battery preservation, zero screen flashes, and undisturbed offline reading, all Gemini AI menus, buttons, settings cards, and prompts are **strictly disabled and 100% hidden** on E-Ink devices or when in E-Ink display mode. On E-Ink, note sharing generates pure classic high-contrast typography cards in 0.05 seconds with zero network calls.

---

## 🖼️ Feature Showcase Gallery

| Dual-Engine E-Ink & LCD/OLED | 2-Page Manga Spread & Vertical Text |
| :---: | :---: |
| ![Dual-Engine Display Adaptation](docs/images/feature_eink_lcd_dual.jpg) | ![2-Page Manga Spreads, Vertical Text & 12 Formats](docs/images/feature_manga_vertical_formats.jpg) |
| **Zero-animation E-Ink high contrast vs. 4 LCD/OLED eye-care themes & foldables** | **RTL/LTR facing spread, `+1p` shift, Japanese/Chinese Tategaki & 12 formats** |

| USB-C DAC TTS & Offline Study Tools | 10 Languages, Cloud Sync & Export |
| :---: | :---: |
| ![USB-C DAC Audio TTS & Offline Study Tools](docs/images/feature_tts_vocab_study.jpg) | ![10 Global Languages, Cloud Sync & Knowledge Export](docs/images/feature_sync_export_10lang.jpg) |
| **USB-C DAC earphones, inline remotes, Sleep Timer, StarDict & Anki `.tsv` export** | **10 native languages + 10 guides, Google Drive/WebDAV 3-way sync & Obsidian `.md`** |

| Smart Multi-Quote Social Dispatch (Story vs. Feed) | Rich Reading Milestone & Stats Sharing |
| :---: | :---: |
| ![Smart Multi-Quote Social Dispatch](docs/images/feature_social_quote_dispatch.jpg) | ![Rich Reading Milestone & Stats Sharing with Currently Reading Books](docs/images/feature_reading_stats_currently_reading.jpg) |
| **9:16 bundled Story cards, 1:1 Feed carousels, Mind Map & Email ZIP archive** | **Pure-Canvas Weekly/Monthly/Yearly stats & shareable Currently Reading Books card** |

---

## 📊 E-Ink vs. LCD/OLED Feature Bifurcation Matrix

Aether SAGA automatically detects display panel physics (reflective e-paper vs. emissive LCD/OLED) and dynamically bifurcates features and UI:

| Feature Category | E-Ink Devices (Monochrome & Color) | Smartphones · Tablets · Foldables (LCD / OLED) |
| :--- | :--- | :--- |
| **Target Hardware & Profiles** | 6"~13.3" E-Ink readers (Monochrome & 4096-color e-paper optimized) | Standard Android phones/tablets, **Foldable Main/Ultra**, **Clamshell Foldable (Main 22:9 & Cover)** |
| **Reading Color Themes** | **Pure Paper/Ink High-Contrast Locked** (blocks software color tints that degrade reflective contrast) | **4 Eye-Care Themes Supported** (`Natural White` / `Warm Sepia` / `Night Charcoal` / `OLED True Black`) |
| **Brightness & Lighting** | **Direct Hardware Frontlight (CTM) Integration** (eliminates muddy software dim overlays) | **0–100% In-App Brightness Slider** + **Warm Amber (Blue-Light Filter)** eye-protection overlay |
| **Anti-Ghosting & Refresh** | **1–30 Page Full-Screen Refresh Cycle** setting exposed + hardware key forced refresh | Refresh menu automatically hidden for zero-ghosting 60–120Hz LCD/OLED panels |
| **Typography Enhancement** | **10-Step Edge Stroke Booster & `ALPHA_8` Buffer** (razor-sharp ink outlines on e-paper) | **Subpixel Anti-Aliasing & OpenType Variable Weight** (smooth glyph rendering on high-DPI color screens) |
| **UI Borders & Scrollbars** | **2px High-Contrast Charcoal Outlines**, dotted dividers, persistent **7dp `EinkScrollBarView`** | Soft backdrop dim (`0.35f`), card elevation shadows, rounded bottom sheets & slim scrollbars |
| **Gemini AI Reading Assistant (Beta)** | **100% Completely Deactivated on E-Ink** (Zero resource/battery waste, 0% screen flicker, all menus/cards hidden, renders pure classic typography cards in 0.05s) | **Dedicated In-App REST API Pipeline [Beta]**: Direct in-app Gemini 1.5 Flash communication, 1-step API key prompt, Hourglass (⏳) status dialog, and 1-click 1080p SNS discussion cards |
| **Smart TTS Read-Aloud** | **Bluetooth/Headset Safety Gate** (prevents accidental speaker noise) + 3-step offline pitch (`0.8x/1.0x/1.2x`) | **Immediate Speaker/Earphone Playback** + **Voice Studio** (multi-speaker dialogue/narrator split & persona presets) |
| **SNS Card Sharing Channels** | **Gallery Save, KakaoTalk, Instagram, Threads, X, Facebook** (hides cellular SMS on Wi-Fi-only readers) | **Gallery Save, KakaoTalk, Instagram (1:1 Feed / 9:16 Story), Threads, X, Facebook, and SMS** |
| **Sync Notification UI** | Flicker-free **Instant High-Contrast Modal Dialog** for remote reading position jumps | Smooth top-down **Floating Snackbar Banner** (8-second auto-dismiss with 1-click jump action) |

---

## 🌟 Highlighted Special Features

### ✨ 0-0. 2-Page Comic/PDF Spread (RTL/LTR + Shift), Metadata Editor, EPUB Code/Quote Blocks, PDF Text Search/Copy, Highlights Search & Nested TOC (Ver. 2.9)
* **2-Page Facing Spread for Comics (`CBZ/CBR/ZIP`) & Scanned Manga `PDF` (`SpreadPairingHelper`, `PdfAndCbzContainers.kt`)**:
  * Automatic 2-page facing spread (`AUTO` on wide LCD/OLED tablets, foldables & landscape; `DOUBLE` / `SINGLE` overrides; PDF `DOUBLE_PAGE_AUTO`) with spine-flush alignment, automatic solo display for already-merged wide spreads (`w > h * 1.15f`), and exact raw-page restoration on rotation/mode switch.
  * Full **RTL (Right-to-Left Japanese Manga)** vs **LTR (Left-to-Right Korean/Western)** page pairing (`[N+1 | N]` vs `[N | N+1]`) with spatial touch/swipe inversion while keeping physical volume keys, Bluetooth remotes, and auto-turn logically forward/backward.
  * **Cover Solo + 1-Tap `[⇄ +1p Shift]` Alignment** and **Per-Book Settings Memory** (backed up & synced via Google Drive/local JSON).
* **10-Language Global UI & 10 Illustrated Official User Guides (`L10n.kt`, `assets/i18n/`, `assets/books/`)**:
  * Supports **Korean (`ko`, top-priority default)** plus 9 languages in alphabetical order: **Deutsch (`de`), English (`en`), Español (`es`), Français (`fr`), Italiano (`it`), 日本語 (`ja`), Português (`pt`), 简体中文 (`zh-CN`), 繁體中文 (`zh-TW`)** with authentic native e-reader terminology, 0-overflow 6" E-Ink quickbar labels, `GB18030`/`Big5` TXT encoding support, multilingual series grouping (`第N巻`/`第N卷`/`第N集`/`Tome`/`Band`/`Livro`), and **10 localized illustrated User Guide EPUBs**.
* **7 New Modular Reading & Library Extensions (`features/`, `engine/`)**:
  * **Vertical Text (`VerticalTextLayoutEngine`)** for Japanese/Traditional Chinese (`縦書き / 縱排`) with RTL touch navigation, **Zero-Dependency `FB2`/`.fb2.zip` (`Fb2Container`)**, **Vocabulary Builder + Anki `.tsv` export (`VocabularyManager`, integrated with StarDict)**, **TTS Sleep Timer (`TtsSleepTimer`)**, **Watch Folder Auto-Scan (`WatchFolderScanner`)**, **Book Star Rating & One-Line Review (`BookReviewDialog`, synced + YAML export)**, and **Chapter Progress Ticks (`ChapterTickSeekBar`)**.
* **USB-C Earphone & USB-C DAC TTS Support + Inline Remote Control (`TtsEngineController.kt`, `MediaButtonSessionHelper.kt`)**: E-Ink audio safety gate supports Bluetooth, 3.5mm wired, `TYPE_USB_HEADSET`, and `TYPE_USB_DEVICE` (USB-C DAC dongles & headphones), with foreground inline play/pause & next/prev sentence remote control and a curated offline voice picker.
* **Hardened Google Drive Cloud Sync & Manual Upload (`GoogleDriveSyncHelper.kt`)**: Android 11+ `<queries>` Drive recognition, Cloud vs Local URI verification badge, front-and-center `[☁ Manual Drive Upload]` button, 3-stage SAF stream fallback (`"wt"`→`"w"`→default), last-saved timestamp, and E-Ink-safe confirmation dialogs.
* **Book Metadata Direct Editor (`features/library/BookMetadataEditorDialog.kt`)**: Long-press any book in the library to edit its title, author, or assign/reset a custom cover image (with OOM-safe disk subsampling `CoverCache.storeFile`, automatic `highlights` metadata sync, and instant `thumbCache` invalidation).
* **EPUB Technical Code Blocks & Editorial Blockquotes (`BookTableSpan.kt`, `EpubContainer.kt`)**: Native `CodeBlockSpan` (monospace font, luminance-adaptive shaded box + left accent bar for both E-Ink/Light and Dark/OLED Black themes) and `BookQuoteSpan` (vertical bar + indent + italic) preserve indentation and line breaks in technical books and essays.
* **Zero-Dependency PDF Text Layer Search & Real Text Copy (`PdfTextExtractor.kt`, `PdfAndCbzContainers.kt`)**: Pure-Kotlin PDF `FlateDecode` & uncompressed stream parser (`Tj`/`TJ`/`'`/`"` + `ToUnicode` CMap) with non-blocking background cache warm-up (`warmTextCacheAsync()`), unlocking keyword search and real text copy in PDFs without native binaries.
* **Highlights Archive Live Search & Nested EPUB TOC (`LibraryActivity.kt`, `EpubContainer.kt`)**: Real-time keyword search bar in the global highlights archive (synchronized with E-Ink `DottedDividerView` visibility) and depth-indented (`"  └ "`) nested NCX `<navPoint>` Table of Contents.

### 🌐 0-1. Fullscreen Image Pinch-Zoom, Unified Google Drive Auto-Save, OPDS 1.2, Markdown Export, Series/Tags & Reading Goals (Ver. 2.8)
* **Fullscreen Image Pinch-Zoom & Image Card Share (`ImageZoomDialog.kt`, `ImageCardRenderer.kt`)**: Long-press EPUB/HTML illustrations or CBZ pages for smooth `1.0x..4.5x` pinch-to-zoom, 1-finger panning, 90° rotation, raw image save, and 1:1 / 9:16 image reading card sharing.
* **Book Picker Cover Thumbnails, Duplicate Alerts & Permanent Highlight Archive (`PickerCoverThumbnailer.kt`, `FileImportManager.kt`)**: Async cover/first-page previews in the book picker, 3-tier duplicate book detection, and permanent highlight preservation when removing books from the shelf.
* **Unified Backup & Google Drive Auto-Save (`GoogleDriveSyncHelper.kt`, `BackupRestoreManager.kt`)**: Single lossless `aether_saga_backup_v2` schema with 3-way merge and periodic SAF auto-save (`Off / 5 / 10 / 15 / 30 min`) plus manual backup.
* **OPDS 1.2 Catalog Browser (`features/opds/`)**: Zero-dependency `HttpURLConnection` + `DocumentBuilderFactory` Atom client for Calibre-Web, Kavita, Komga, and Standard Ebooks (supports Basic Auth, pagination, and 1-tap download with automatic metadata/cover registration).
* **Direct Markdown (Obsidian/Notion) & Plain Text Export (`features/share/MarkdownNoteExporter.kt`)**: Exports highlights & memos directly to `.md` (with YAML frontmatter) or `.txt`, saving locally to `Documents/AetherSAGA_Notes/` or sharing straight to Obsidian, Notion, and Drive via Android share sheet.
* **Auto Series Grouping & Batch Book Tags (`features/library/LibraryOrganizer.kt`)**: Automatically groups multi-volume series in natural order (e.g., `1권/2권`, `Vol. 1/Vol. 2`) while excluding years (`1984`, `2001`), plus single/batch `#tag` assignment and instant shelf filtering.
* **Daily & Yearly Reading Goals (`features/stats/ReadingGoalHelper.kt`)**: Tracks daily reading minutes and yearly completed book targets with E-Ink/LCD progress bars inside the Reading Stats Dashboard.
* **Automated CI & Expanded Unit Tests (`.github/workflows/android-ci.yml`, `V27AndV28CoreTest.kt`)**: GitHub Actions CI runs JVM unit tests, Android Lint, and R8 release verification on every push.

### 📑 0-A. Pro PDF, Comic Spread, EPUB Table/Footnote, Office Formats & Offline StarDict Engine (Ver. 2.7)
* **PDF Pro Layout & E-Ink Scan Booster (`PdfAndCbzContainers.kt`)**:
  * **Auto Margin Crop (`AUTO_CROP`)**: 240px cached ink-bounds probe trims wasted white margins automatically on 6" E-Ink screens.
  * **Half-Page (`HALF_SPLIT`) & 2-Column Academic (`TWO_COLUMN`) Slicing**: Splits tall or two-column papers into crisp virtual slices (Top/Bottom or 4-Quadrant) with strict `destClip` masking and single-pass `ColorMatrix` contrast boost / dark-mode inversion.
* **CBZ / Comic Lazy Double-Page Spread Split (`ArchiveStreamManager.kt`)**:
  * Uses `BitmapRegionDecoder` to decode only the active half of wide spreads (`w > h * 1.15f`), cutting RAM by 50% and doubling sharpness on 2GB E-Ink devices, with automatic RTL (Manga) / LTR (Comics) ordering.
* **EPUB Native Tables & Single-Tap Inline Footnotes (`BookTableSpan.kt`)**:
  * Zero-dependency Canvas `BookTableSpan` renders HTML `<table>` elements with proportional columns, 1.5px E-Ink borders, and automatic row chunking so tall tables never clip.
  * `FootnoteLinkSpan` turns `<a href="#fn...">` markers into single-tap inline footnote popups (`InlineFootnoteResolver`) without intercepting margin page turns.
* **Zero-Dependency `DOCX`, `ODT`, and `HTML`/`HTM` Support (`DocxAndHtmlContainers.kt`)**:
  * Streams `word/document.xml` (DOCX) and `content.xml` (ODT) via `XmlPullParser` in 24KB chunks; `HtmlContainer` auto-detects UTF-8/CP949/BOM charsets and lazily parses 32KB block-aligned chunks with table preservation.
* **Offline StarDict Dictionary (`features/dict/StarDictEngine.kt`)**:
  * Pure-Kotlin `.ifo` / `.idx` / `.dict` / `.dict.dz` (dictzip Random-Access chunk seeking) engine with streaming sparse index (zero full-file heap allocation) and English/Korean stem/particle matching. Accessible in one tap from the E-Ink selection bar (`[📖 사전]`).
* **E-Ink Zero-Drag Selection Bar & WebDAV 3-Way Highlight Sync**:
  * Tap-to-extend sentence selection bar with cross-page continuation (`다음 페이지 이어선택 ⏭`), plus WebDAV automatic cloud sync with deduplicated 3-way highlight merging across devices.

### 🤖 0. E-Ink AI Complete Deactivation & LCD/OLED In-App Gemini 1.5 Flash REST API Integration [Beta Preview] (Ver. 2.6)
* **Beta Feature Notice**:
  * The Gemini AI reading companion, in-app discussion, and cross-book serendipity synthesis are experimental **Beta features** designed exclusively for LCD/OLED devices with user-provided free Google Gemini API keys.
* **Complete AI Deactivation on E-Ink Hardware**:
  * On E-Ink e-readers, all Gemini AI menus, buttons, and drawer categories are completely hidden to eliminate battery drain, unnecessary screen flash, and awkward browser redirect kicks.
  * Memo and reflection card sharing instantly generates 100% classic high-contrast monochrome typography cards in 0.05 seconds with zero network calls and zero delay.
* **Direct In-App Gemini 1.5 Flash REST API Client (`GeminiApiClient.kt`)**:
  * On LCD/OLED devices, communicate directly with Google's Gemini 1.5 Flash endpoint via pure HTTPS REST without requiring external browsers or apps.
  * In-app 1-step API key registration dialog (`showApiKeyInputDialog`) for instant activation.
  * In-memory LRU cache (30 recent queries) for instant 0ms responses on repeated prompts.
* **Hourglass (⏳) Activity Status Indicator**:
  * Displays a dedicated loading dialog with an hourglass icon while Gemini synthesizes philosophical insights: *"⏳ Gemini AI is analyzing intellectual synergies... ✨"*.
* **1-Click 1080p Social Discussion Card Synthesizer (`DiscussionCardSynthesizer.kt`)**:
  * Transforms in-book dialogues and philosophical discussions into aesthetic 1080×1080 square cards for Instagram, Threads, and KakaoTalk with one tap.
* **Cross-Book Serendipity Cards (`CrossBookSerendipityEngine.kt`)**:
  * Generates intellectual synergy bridges between notes from past books and current reads, highlighted by an Indigo AI insight badge on LCD or a crisp keyword badge on E-Ink.
* **Official User Guide EPUB Overhaul with Realistic Operational Visuals**:
  * Fully updated user guide featuring authentic app screen mockups illustrating live dialogues, stats dashboards, reading rulers, and social cards.

### 📱 1. Foldable & Clamshell Live Responsive Engine (Ver. 2.5)
* **Foldable (`2176×1812` / `2184×1968`) & Clamshell (`2640×1080` Main & `748×720` / `512×260` Cover)**: Dedicated resolution profiles automatically adjust margins (`0.85x` compact on narrow cover screens, `1.1x` balanced on wide screens) and enable **2-Column (Dual-Page)** spread views on unfolded tablets.
* **Seamless Fold↔Unfold Live Repagination**: Folding or unfolding your device preserves 100% of your exact character offset (`currentRawOffset`) while dynamically reflowing text, high-res inline EPUB images (up to `2800px`), and CBZ/ZIP comic viewports without restarting the activity.
* **21-Diagram Bundled Official User Guide (`AetherSAGA_User_Guide.epub`)**: Every chapter and subsection (`<h2>`) of the built-in user guide includes a custom high-resolution infographic diagram (21 diagrams total + cover) explaining every feature visually.
* **Gemini AI Reading Assistant (Beta) In-App 1:1 Multi-Turn Chat**: Discuss books right inside the reader popup with 3-genre context detection (Literature, Tech Tutor, History) and toggle the feature On/Off anytime from both **Main Settings** and **In-Reader Settings**.

### 📚 1. Direct Main-Screen Bookshelf Workflows & Unified Share (Ver. 2.1)
Access core reading assets directly from your library shelf without having to open the reader:
* **Unified Reading Notes & Progress Share (`[📢 독서 기록 공유]`)**: Consolidated single sharing entrypoint in the library toolbar. Features a persistent `[✓] 📊 Book Info & Progress` option, bi-directional `[✓] Select All` checkbox synchronization, and Instagram Story 600-character dynamic budget with zero text truncation (`...`).
* **On-Demand Self-Healing Book Relinking**: If a book file is moved into a new subfolder within your library directory, tapping it from the shelf or reading notes triggers an instantaneous on-demand BFS search that self-heals Room DB paths and bookmarks seamlessly with zero battery drain.
* **Intelligent Book Sorting & Dotted Divider**: In the share dialog, books with notes, active progress, or completed status are sorted to the top, separated from unread books by a clean dotted divider (`DottedDividerView`) and high-contrast scrollbar.
* **Smart Expandable Highlight Viewer (`[🖍 독서 기록]`)**: Browse all notes and bookmarks across all books with **[더보기 ▾] / [접기 ▴]** toggles, permanent high-contrast scrollbar with optimized card right margin (`rightMargin = dp(10)`) preventing scrollbar overlap, and instant deep-linking back to the exact chapter and offset.
* **Book Metadata Enriched ZIP & Email Export**: Export highlights with distinct book source badges (`📖 《Title》(Author)`) in the checklist, and full book metadata headers across email body and TXT/Markdown documents, complete with Notion/Obsidian multi-book grouping.
* **Universal E-Ink Popup Outlines**: Guaranteed 2px high-contrast charcoal outlines and tactile button borders across all sharing and app-selection dialogs on e-paper.

### 🎨 2. Aesthetic SNS Quote Card & Stats Sharing
Transform your favorite reading moments into beautifully styled, high-resolution shareable image cards with a single tap:
* **Universal In-Book Highlight Tap Shortcut (`[📢 SNS 공유]`)**: Tapping any highlight in the reading view reveals an instant floating anchor (`[✎ Note] | [📢 Share] | [✕ Delete]`) for 1-click quote card generation on all devices (E-Ink & LCD/OLED).
* **Custom Visual Themes**: Export quotes in Paper Minimalist, Warm Amber, Dark Obsidian, or AMOLED Pitch Black styling.
* **Typographic Elegance & Cover Art**: Formatted with book title, author metadata, an impactful 175×248px rounded book cover artwork in the header, quotation marks, and optional user notes without text interference.
* **Smart Multi-Quote Social Dispatch (Story vs. Feed)**:
  * **Story Mode (Dynamic Proportional Layout, Modular Typography & Progress Auto-Fit)**: Automatically bundles selected highlights within a 600-character budget into a 9:16 vertical story card (1080×1920) for Instagram Stories, dynamically distributing vertical space in exact proportion to each note's length, featuring unified tag badges (`26~30px`) and proportional quotation marks (`48~80px`), hero progress typography (`36~58px`) with an infographic progress bar, and original book cover aspect ratios 100% preserved.
  * **Feed / Social Carousel**: Automatically generates individual 1:1 quote cards and dispatches multi-image carousels tailored to each platform's limit (up to 10 for Instagram/Facebook/Threads, up to 4 for X/Twitter) or saves all cards to your local gallery.
* **Rich Reading Milestone & Stats Sharing with "Currently Reading Books"**:
  * Share comprehensive infographics reflecting your real-time reading stats and live interactive trend charts/graphs.
  * **Integrated "Currently Reading Books" Card**: 1:1 square feed and 9:16 vertical story cards now cleanly embed your active book with rounded mini cover artwork (8px), book title, author, format pill badge (EPUB/PDF/CBZ/TXT), current page & recency info, an infographic progress bar with `%` badge, and companion reading books (`+ N more reading`).
  * Text and intent sharing automatically append `📖 Currently Reading: 《Title》(Author) (XX%)`.
  * Choose between **Instagram Story (9:16 vertical infographic report)** or **Instagram Feed (1:1 square card)**, or export to Twitter/X, social messengers, or local gallery with direct feed-launch and clean single-asset story support.

### 🔊 3. Smart TTS Read Aloud System with Live Sentence Highlighting (Ver. 2.1)
Transform books into seamless audiobooks with real-time visual tracking:
* **Floating TTS Bar Row 2 Quick Controls**: One-click `[ 📑 Current Chapter Only: ON/OFF ]` bedtime toggle and direct `[ 🎙️ Voice/Pitch Settings ]` button right on the floating bar.
* **Voice Studio Speaker Sample Previews (`🔊`)**: Offline audio previews for all voices, pitches (0.8x/1.0x/1.2x), and reading personas (Novel, News, Bedtime) without leaving the studio.
* **Universal Sleep Screen Cover On/Off Toggle**: Clear, high-visibility `[ OFF ○ ] ↔ [ ON ● ]` toggle switch accessible across all devices (defaults to OFF).
* **Library Continue Reading 100% Full-Width Track ProgressBar**: Dual-layer progress bar with a full-width light background track (with 1px crisp border on E-ink) showing 0% to 100% progress clearly across both E-ink and LCD while keeping `%` progress text intact. Upgraded the straight line to a true rounded progress bar with background track and clip progress fill while keeping `%` progress text intact.
Transform books into seamless audiobooks with real-time visual tracking:
* **Floating TTS Control Panel**: Floating non-intrusive control bar with Play/Pause (`▶`/`❚❚`), Stop (`⏹`), Sentence Back/Forward (`◀◀`/`▶▶`), and 6-level one-touch speed presets (**0.5x ~ 2.0x**).
* **Live Sentence Highlighting**: Real-time visual tracking on screen—soft warm amber highlight on LCD/OLED, crisp underline and 10% grayscale on E-Ink panels.
* **Tap-to-Speak Sentence Jump**: Tap any sentence in the book while the TTS bar is up to immediately jump and read aloud from that exact point.
* **Zero Word-Severing Across Page Boundaries**: Segmented sentence pipeline delivers whole utterances to the TTS engine without cutting words mid-sentence, automatically turning pages smoothly.
* **Airtight Screen-On & Zero Screen Timeout**: Completely prevents device screen timeout, screensavers, and internal idle dimming via triple-protection pipeline (Window FLAG_KEEP_SCREEN_ON + View.keepScreenOn + PowerManager WakeLock) during playback.

### ⚡ 4. Bifurcation Display Architecture (Hardware-Aware)
A dual-rendering pipeline that adapts precisely to your display hardware:
* **E-Ink Mode (Mono & Color E-Ink)**:
  * Eliminates software color filters and battery-draining animations to protect raw e-paper contrast.
  * Replaces flat UI borders with specialized **anti-ghosting dotted dividers** (`DashPathEffect([3dp, 3dp])`).
  * Configurable full-screen flash refresh (**1–30 pages**) to wipe residual e-ink particles.
  * 10-level edge sharpness stroke booster and frontlight brightness/warmth controls.
* **LCD / OLED Mode**:
  * 7 immersive eye-care themes (Pure White, Warm Amber, Paper Cream, Mint Breeze, Lavender Fog, Deep Charcoal, AMOLED Pitch Black) with adjustable night filters.

### 📊 4. Native Reading Analytics & Habit Heatmap
* Built-in, zero-dependency **pure Canvas line chart engine** (weekly, monthly, annual reading trends).
* Real-time **Words Per Minute (WPM)** reading speed calculator, estimated remaining reading time, and reading progress scrubbers.
* Lifetime reading statistics permanently retained even when book files are removed.

### 🎧 5. Dual-Engine TTS & Hands-Free Audio Controls
* Background text-to-speech engine with synchronized sentence auto-scrolling.
* Full **Bluetooth earphone & headset media key integration** (play, pause, next/previous sentence) for comfortable hands-free listening.

### 🎴 6. Highlight Flashcards & Export Tools
* **Flashcard Spaced Repetition**: Turn highlights and notes into study flashcards with interactive flip animations.
* **ZIP & Email Export**: Export quotes and bookmarks into standard Markdown and TXT archives with full book metadata headers.

### 🏛️ 7. Feature Modularization & Extreme Speed/Stability Optimizations (Ver. 2.5.1)
* **Clean Feature Packages (`com.aether.reader.features.*`)**: Isolated modules for `features.stats` (StatsCardRenderer), `features.share` (QuoteCardRenderer, HighlightsZipExporter, DirectEmailSender), `features.sync` (WebDavSyncManager), and `features.tts` (TtsEngineController) with `typealias` backward compatibility.
* **0ms UI Thread Tab Switching**: Pre-computes page estimates on `Dispatchers.IO` and caches them in a `ConcurrentHashMap`, completely eliminating synchronous disk I/O on UI thread during stats tab switching.
* **6-Chapter Bounded LRU Cache**: Constrains `layoutCache` with `removeEldestEntry { size > 6 }` preventing OOM in multi-hour reading sessions.
* **Thread-Safe Bitmap Pools**: Guarded bitmap allocation, recycling, and swap routines preventing native crashes under rapid page flipping.
* **Single-Pass RGB_565 CoverCache**: Cuts bitmap allocation overhead in half by drawing scaled covers in a single canvas pass.
* **Composite SQLite Indexing**: Non-destructive indices (`index_books_lastRead`, `index_books_title`, `index_highlights_bookPath_chapter`) accelerate shelf sorting and highlight retrieval.
* **Scrollbar Gutter Standardization (10dp)**: Standardizes a clean 10dp right gutter across all scrollable modal dialogs (reading notes share, zip export, stats dashboard, Gemini AI, email share), completely eliminating scrollbar overlap with inner cards and input boxes.

---

## 📚 Core Reading Features (At a Glance)

| Feature | Capabilities |
| :--- | :--- |
| **Supported Formats** | **EPUB (v2/v3)** with TOC & CSS • **TXT** (streaming for 100MB+ files) • **PDF** (hardware-accelerated, dual-page mode) • **CBZ/ZIP** (manga right-to-left) |
| **Paging Engine** | Mathematical line breaking via native `StaticLayout` • **6-Chapter bounded LRU cache** for instant page turns • Zero memory leaks with aggressive bitmap recycling |
| **Typography & UI** | 8pt–32pt font scaling, custom TTF/OTF font loader, margin/line-spacing tuning, 3×3 customizable touch zones, and physical volume key page flipping |
| **Annotation Tools** | Multi-color highlights, inline footnote popovers, quick bookmarks, and exportable reading journals |

---

## 🛠️ Technology Stack

* **Language & Concurrency**: Kotlin 1.9+, Coroutines & StateFlow (Structured Concurrency)
* **UI Framework**: Pure Android Native Framework Views (`ViewBinding`), zero heavy UI toolkits
* **Local Persistence**: Android Jetpack Room (KSP) with SQLite
* **Typography Engine**: Sub-pixel `StaticLayout` & hardware `Paint`
* **Distribution Package**: ~2.5 MB standalone APK (including 24-diagram official EPUB user guide), zero multi-dex overhead

---

## 📦 Building from Source

```bash
# Clone the repository
git clone https://github.com/jayjung1230-dot/AetherSAGA.git
cd AetherSAGA

# Run the 50 unit tests
./gradlew test

# Assemble Release APK (~2.5 MB)
./gradlew assembleRelease
```

---

## 📄 License

This project is licensed under the terms of the **Apache License 2.0**.  
See the [LICENSE](./LICENSE) file for details.

<p align="center">
  Crafted with care for passionate readers, e-ink lovers, and minimalism advocates.<br>
  <strong>Aether SAGA © 2026 jayjung1230-dot</strong>
</p>
