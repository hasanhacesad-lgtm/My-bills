# Fawateeri (My-bills) — Binding Design Contract v1.0

**Issued:** 2026-12-25 17:26 TRT (UTC+03:00)  
**Status:** OWNER-APPROVED / MANDATORY  
**Application:** Fawateeri — فواتيري (native Android, Kotlin, Jetpack Compose)  
**Original design:** Google Stitch / Arabic Daily Expense Tracker, complete owner-supplied export imported at commit `46f49c10520b05e3a1eeff62e4ec6cb4ff14e630`.  
**Canonical source:** [design/stitch/](design/stitch/README.md), including the 9 original HTML artboards, corresponding previews, design system, font assets, icon assets, and SHA-256 inventory.

## 1. Non-negotiable design authority

**The Stitch design is the ORIGINAL, APPROVED PRODUCT DESIGN of Fawateeri, not a mere reference, inspiration, recommendation, approximation, or optional example. Design fidelity is a binding acceptance requirement for every native UI implementation, repair, refactor, and future feature that touches the approved design.**

Implement the original design as authored and approved by the owner. Do not invent an alternative layout, visual style, component hierarchy, typography, control placement, or interaction on the basis of convenience, framework defaults, AI interpretation, or an assumption that similar colors are sufficient. Matching only the palette is not compliance. If an implementation diverges from the original design without explicit owner approval, mark it noncompliant; correct the affected scope before sign-off.

The only exception is a **specific, explicit subsequent owner-approved change**, documented in the applicable execution contract. That change overrides only its specified part of the original design. In particular, the originally exported name/price rows must incorporate the newer owner-approved quantity and unit-price requirement and the Clothing & Shoes category; this does not authorize redesigning the editor. Preserve the rest of the approved design. If instructions conflict or a faithful native implementation is genuinely infeasible, report the exact conflict, proposed alternative and consequences; obtain owner approval before changing the design.

## 2. Mandatory preparation and implementation

- Before editing any screen, read this contract, [the original design index](design/stitch/README.md), `design/stitch/design_system.md`, and the corresponding original `code.html` and `screen.png` files. Verify the relevant assets against `design/stitch/SHA256SUMS`. Inspect the real current Compose source and wiring; map each approved control/state to its native counterpart before changing code.
- Implement using native Kotlin / Jetpack Compose components, not WebView, HTML embedding, static screenshots, or decorative placeholders. Original HTML and previews bind visual identity, hierarchy, layout, order, geometry, spacing, relative sizes, corners, contrast, colors, typography, icon family, labels, screen states and described interactions. Use actual Android insets, density, RTL, keyboard behavior and scrollable content, not hard-coded browser pixel dimensions or simulated system bars.
- Use the official bundled Rubik Arabic-capable weights 400/500/600/700 and maintain the approved actual typography hierarchy. Use archived Material Symbols Rounded assets to match icon geometry. Respect source licenses. Resolve missing glyphs with glyph-specific fallback rather than replacing the Arabic font. Do not substitute icon packs or fake font weights. Keep reference imagery separate from product assets.
- Preserve existing Firebase integration, user data, and real functionality. Derive values from actual records; never hard-code prototype examples or display fake controls/analytics. Do not rewrite storage/calculation/authorization logic just to match mock data. Maintain approved native navigation and scroll behavior.
- The design contract sets a quality and fidelity requirement, **not permission to modify unrelated paths or implement unapproved features**. The current owner-approved execution contract remains the strict phase/file/symbol scope gate. No automatic Git/release writes, schema changes, or Firebase deployment authorization. Reference updates require explicit owner approval, with revision history and new checksums.

## 3. Required screen-by-screen acceptance evidence

For the affected screen or state, inspect its actual original screenshot and HTML, and produce a native visual comparison using a consistent viewport/scale, same data/state and comparable safe areas. Report discrepancies explicitly rather than declaring a generic visual match. Compare:

1. Layout hierarchy and positioning, margins, spacing, radius and alignment.
2. Actual Arabic Rubik weight/size/line height, readable currency symbols and numerical contrast.
3. Icons, palette, surface treatments, navigation control placement and selection state.
4. Interactions through the real mounted native screen, including inputs, scroll, add/edit/delete/save or other applicable actions, and persistent data/validation.
5. Empty, populated, expanded and error states relevant to the phase. For example, the original editor must remain one continuous borderless list with real editable rows; no competing manual aggregate section or fake input. Apply owner-approved overrides only in the specified scope.

Use a physical-device screenshot where available; otherwise use controlled rendered Compose/emulator evidence and state explicitly which device or visuals remain unverified. Do not declare a stage visually accepted based solely on successful compilation, unit tests, or a color match. Device acceptance remains owner-controlled.

## 4. Agent handoff and report

Every future Gemini/implementation instruction affecting UI must cite this file and the exact original design files for the affected screen(s); review outcomes against both the active execution scope and this contract. The final report must be a complete English Markdown document in AI Studio Artifacts, including exact source paths, visual comparison evidence, test/build results actually obtained, deviations and pending verification. Do not claim full fidelity if the comparison has not been performed. Stop after the authorized phase.
