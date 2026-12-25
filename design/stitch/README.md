# Fawateeri / فواتيري — original approved Stitch design v1.0

**Source:** Google Stitch project Arabic Daily Expense Tracker, owner-supplied complete export `stitch_arabic_daily_expense_tracker (1).zip`, exported 2026-12-25. Original ZIP SHA-256: `198e18afccd5ebb5395bbaf7c18541f4b8e79c9e2d661e4e3d63737d04b57972`. Export integrity verified; 9 unique HTML artboards, 9 design previews, one design-system Markdown file, 2 separately identified inspiration images. Original export files are preserved byte-for-byte under named directories; this reference is not an executable web app.

## Binding implementation use

**MANDATORY:** This Stitch snapshot is the **original, owner-approved design of Fawateeri**, not an example, inspiration, optional reference, or permission to redesign. The native implementation must conform to the original design and the [binding Design Contract v1.0](../../DESIGN_CONTRACT.md). Only an explicit subsequent owner-approved design change may override the affected element. Read the root contract before beginning or revising any UI work.

Read this README, the applicable artboard's `code.html` and `screen.png`, and `design_system.md` before any corresponding native UI change. Use this snapshot instead of the incomplete historical `design/___________Home.html`. Implement in native Kotlin / Jetpack Compose, NOT HTML/WebView. Match hierarchy, typography, icon geometry, color, spacing, shapes, control placement, and app states. Derive dp/sp from the reference and actual device density, not its fixed screenshot pixel dimensions. Preserve system navigation, IME, RTL and scrolling. Some exported images are scroll-height screenshots or cropped viewport states; use HTML geometry and real device safe areas rather than stretching the images. Use real application state/Firestore data; no sample/demo numbers or simulated actions in production. Never treat reference scripts, old prompts, prototypes, or their sample data as authoritative application logic. No hotlinking prototype images or font CDNs at runtime. No source, dependencies, permissions, signing, database, or release changes are authorized by this document alone: use the current explicitly approved execution contract.

## Complete screen-state map

| State | Native destination | Reference folder | Original export folder |
| --- | --- | --- | --- |
| Home / balance | HomeScreen + BalanceCarousel | [home](screens/home/) | home |
| Invoice editor / closed analysis | InvoiceEditorScreen | [invoice-editor-collapsed](screens/invoice-editor-collapsed/) | collapsed |
| Invoice editor / expanded analysis | Same editor | [invoice-editor-expanded-analysis](screens/invoice-editor-expanded-analysis/) | expanded_analysis |
| Category picker open | Same editor | [invoice-editor-category-selection](screens/invoice-editor-category-selection/) | category_selection |
| New income | IncomeEntryScreen | [income-entry](screens/income-entry/) | _1 |
| Analytics monthly | AnalyticsScreen | [analytics-monthly](screens/analytics-monthly/) | _2 |
| Analytics weekly | Same screen | [analytics-weekly](screens/analytics-weekly/) | _3 |
| Analytics spending trend | Same screen, carousel page | [analytics-spending-trend](screens/analytics-spending-trend/) | _4 |
| Income history | HomeScreen + BalanceCarousel, other page | [income-history](screens/income-history/) | _5 |

The two supplied inspiration images are preserved in [inspiration](inspiration/); they are not application screens, logos, or resources to ship in the APK. Their folder names are normalized, contents unchanged. Original HTML has relative links using Stitch's internal paths and calls web CDNs: preserved intentionally as raw source evidence, not an offline working web prototype or production dependency.

## Authoritative visual identity and latest decisions

Use the actual approved orange-red / stone-gray / black color tokens in `design_system.md` and HTML. The old front-matter phrase about green/lime is stale; do not use those colors. Preserve Arabic labels «الفواتير» and «إضافة فاتورة». The reference editor has name + price; owner's newer decision supersedes this: name + quantity + unit price, editable product lines, category below, add row immediately, exact automatic totals, optional documentation photo, read-only date and current currency decision (compact currency icon; no FX or mixed-currency totals). Also add «ملابس وأحذية» (CLOTHING_SHOES) only by the approved contract; don't add a different category solely because a mock screen shows it. The category selection preview is visually inconsistent with the newer flat editor; use its picker as reference, not duplicate framed inputs. Do not adopt hard-coded sample incomes, analytics, dates, percentages, or seed data. Income and analytics carousel pages reflect appropriate cycle and selected period; preserve prior cycles and actual record amounts. Review the current owner-approved scope before implementing currency, income, or analytics changes.

## Typography — official full Rubik, not the old Latin subset

[Official Google Fonts source](https://github.com/google/fonts/tree/ba5b6e57f9ba58c967fbe54dafb5eaa12fcc77c9/ofl/rubik), commit `ba5b6e57f9ba58c967fbe54dafb5eaa12fcc77c9`. Original upright variable [Rubik[wght].ttf](fonts/rubik/Rubik%5Bwght%5D.ttf), metadata and [SIL OFL 1.1](fonts/rubik/OFL.txt) are bundled. Four static instances were generated from that exact source using fontTools varLib.instancer with updateFontNames=True and wght=400/500/600/700. They are provided to simplify native minSdk 24 compatibility. All have 885 mapped characters, including Arabic letters and Arabic-Indic numeral characters, GSUB/GPOS tables and actual distinct OS/2 weight classes. U+20BA (Turkish lira) is not present in the source; permit glyph-specific system fallback and test currency rendering on device. Never substitute a Latin-only font or fake four font weights. When using these resources in native app, include OFL notice as required.
 
| Asset | Weight | Use |
| --- | --- | --- |
| Rubik-Regular.ttf | 400 | body, secondary labels |
| Rubik-Medium.ttf | 500 | labels/actions |
| Rubik-SemiBold.ttf | 600 | sections and emphasized labels |
| Rubik-Bold.ttf | 700 | headlines and prominent amounts |

Follow the typography tokens in the design system. Do not impose negative tracking on Arabic. Confirm real Arabic shaping and weight on native device; static binary checks alone are not device acceptance.

## Icons

The exported HTML uses Google Material Symbols Rounded. [Pinned official source](https://github.com/google/material-design-icons/tree/10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7/symbols/web), commit `10ecc14790612ca8fd164e3f4ffe9c16fc50d5b7`. The 22 observed ligatures are archived as default 24px Rounded SVGs; additional category and checkroom SVGs support the existing Other and approved Clothing/Shoes category. See [icons](icons/material-symbols-rounded/) and [Apache 2.0 license](icons/material-symbols-rounded/LICENSE.txt). SVGs are visual references for native vectors; inspect source size/fill/weight and states before implementation. Status-bar/navigation glyphs are system UI in the real Android app, not custom app chrome.

## Verification

`SHA256SUMS` covers every source, preview, asset and supporting file except itself; verify from this directory with `sha256sum -c SHA256SUMS`. Review each native implementation against the corresponding reference image and HTML, and test actual controls and persistence through the native entry point; record honest differences and pending on-device verification. Update this reference only when owner approves a design change, preserving history in Git. Completed native implementation is **not** claimed by this reference import.

