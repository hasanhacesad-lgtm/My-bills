---
name: "فواتيري — Daily Payment Tracker"
description: "Arabic-first RTL Android mobile design system for personal daily payment tracking, built on warm off-white surfaces, deep forest green actions, and restrained lime accents."
---

## Overview

A calm, minimal, modern Arabic-first mobile interface for recording daily personal payments. Built on a soft stone-gray canvas (`#E9E9E7`) with clean `#F5F5F3` rounded cards, crisp `#FFFFFF` circular controls, deep black (`#0D0D0D`) typography and floating navigation capsule, and vibrant orange-red (`#FF4F1F`) reserved selectively for primary actions and active navigation indicators.

## Colors

The palette uses a soft stone-gray canvas (`#E9E9E7`), light neutral cards (`#F5F5F3`), pure white (`#FFFFFF`) for circular icon controls and active capsule icons, deep black (`#0D0D0D`) for prominent typography and the floating navigation capsule, charcoal (`#1C1C1C`) for supporting elements and currency symbols, and orange-red (`#FF4F1F`) reserved for primary actions and active indicators.

- **Canvas & Surfaces:** `#E9E9E7` is the screen background, paired with `#F5F5F3` for invoice cards, `#FFFFFF` for circular action buttons, and `#DEDEDA` for secondary surfaces.
- **Primary (`#FF4F1F`):** Orange-red reserved selectively for the central Add Invoice action, primary CTAs, and the active navigation indicator dot.
- **Typography & Supporting Neutrals:** Deep black (`#0D0D0D`) for prominent headings and totals, charcoal (`#1C1C1C`) for currency symbols and supporting elements, `#616161` for accessible secondary text, `#A0A09C` for muted inactive capsule icons, and `#341810` for dark accents.

```yaml
colors:
  surface: "#E9E9E7"
  surface-elevated: "#F5F5F3"
  surface-pure: "#FFFFFF"
  surface-subtle: "#DEDEDA"
  on-surface: "#0D0D0D"
  on-surface-variant: "#616161"
  on-surface-muted: "#616161"
  muted: "#A0A09C"
  primary: "#FF4F1F"
  on-primary: "#272727"
  primary-deep: "#341810"
  primary-soft: "#DEDEDA"
  on-primary-soft: "#341810"
  charcoal: "#1C1C1C"
  nav-surface: "#0D0D0D"
  accent: "#FF4F1F"
  on-accent: "#272727"
  outline: "#616161"
  outline-variant: "#DEDEDA"
  cat-groceries: "#FF4F1F"
  cat-cleaning: "#1C1C1C"
  cat-transport: "#341810"
  cat-services: "#616161"
  cat-other: "#616161"
  error: "#FF4F1F"
  on-error: "#272727"
```

## Typography

Arabic-first RTL typography (`dir="rtl"`) using **Rubik** (`https://fonts.google.com/specimen/Rubik?preview.script=Arab`) as the sole typeface across the entire application, with four native weights establishing a deliberate visual hierarchy:

- **Regular 400 (`body-*`):** body text, input content, dates, descriptions, secondary labels, and supporting information.
- **Medium 500 (`title-md`, `label-*`):** product names, category names, buttons, navigation labels, and interactive controls.
- **SemiBold 600 (`headline-md`, `title-lg`):** section headings, card titles, and secondary emphasis.
- **Bold 700 (`display-*`, `headline-lg`):** main screen titles, remaining balance, invoice totals, and primary monetary values.

Numeric values (amounts, dates, percentages) use `tabular-nums` for clean vertical alignment, while currency symbols remain smaller than monetary values with clear contrast. The Analytics hero card preserves its special LED dot-matrix percentage typography.

Icons: Material Symbols Rounded

```yaml
typography:
  display-lg:
    fontFamily: "Rubik"
    fontSize: 36px
    fontWeight: 700
    lineHeight: 44px
    letterSpacing: -0.5px
  display-lg-mobile:
    fontFamily: "Rubik"
    fontSize: 30px
    fontWeight: 700
    lineHeight: 38px
    letterSpacing: -0.25px
  headline-lg:
    fontFamily: "Rubik"
    fontSize: 24px
    fontWeight: 700
    lineHeight: 32px
    letterSpacing: 0px
  headline-md:
    fontFamily: "Rubik"
    fontSize: 20px
    fontWeight: 600
    lineHeight: 28px
    letterSpacing: 0px
  title-lg:
    fontFamily: "Rubik"
    fontSize: 17px
    fontWeight: 600
    lineHeight: 24px
    letterSpacing: 0px
  title-md:
    fontFamily: "Rubik"
    fontSize: 15px
    fontWeight: 500
    lineHeight: 22px
    letterSpacing: 0px
  body-lg:
    fontFamily: "Rubik"
    fontSize: 15px
    fontWeight: 400
    lineHeight: 22px
    letterSpacing: 0px
  body-md:
    fontFamily: "Rubik"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 20px
    letterSpacing: 0px
  body-sm:
    fontFamily: "Rubik"
    fontSize: 12px
    fontWeight: 400
    lineHeight: 18px
    letterSpacing: 0px
  label-lg:
    fontFamily: "Rubik"
    fontSize: 15px
    fontWeight: 500
    lineHeight: 20px
    letterSpacing: 0px
  label-md:
    fontFamily: "Rubik"
    fontSize: 13px
    fontWeight: 500
    lineHeight: 18px
    letterSpacing: 0px
  label-sm:
    fontFamily: "Rubik"
    fontSize: 12px
    fontWeight: 500
    lineHeight: 16px
    letterSpacing: 0px
```

## Layout & Spacing

Designed for a native Android 360 × 800 mobile viewport (20:9) with explicit top status-bar safe area (24px–28px) and bottom Android gesture-navigation safe area (20px–24px). Content sits on a single-column vertical flow with 20px horizontal page margins and a strict 4px/8px spacing grid. Whitespace and typographic contrast replace card containers and horizontal dividers.

```yaml
spacing:
  xs: 4px
  sm: 8px
  md: 12px
  lg: 16px
  xl: 20px
  2xl: 24px
  3xl: 32px
```

## Elevation & Depth

Flat, paper-like tonal layering with zero drop shadows on list items, rows, or sections. Hierarchy is established by spacing, weight, and subtle surface shifts (`#F0F2ED` canvas to `#FBFDF8` for input pills and `#E5E8E1` for compact interactive chips). Only floating menus (such as the inline category picker popover) use a soft ambient shadow (`0 8px 24px rgba(24, 75, 62, 0.10)`) to separate from the continuous canvas beneath.

## Shapes

Soft, approachable, pill-forward geometry. Primary CTA buttons and search fields use full pill rounding; compact chips and category pills use `full` or `lg` (`16px`); input pills and popovers use `md` (`12px`) to `lg` (`16px`).

```yaml
rounded:
  sm: 8px
  DEFAULT: 12px
  md: 14px
  lg: 18px
  xl: 24px
  full: 9999px
```

## Motion & Micro-interaction

Smooth, restrained transitions. Interactive taps respond within `120ms`, while the inline category analysis ("المزيد" / "إخفاء") expands and collapses smoothly in `220ms` using `cubic-bezier(0.2, 0, 0, 1)`.

```yaml
motion:
  tap:
    duration: 120ms
    delay: 0ms
    timingFunction: ease-out
  expand:
    duration: 220ms
    delay: 0ms
    timingFunction: cubic-bezier(0.2, 0, 0, 1)
```

## Voice & Content Strategy

Direct, warm, everyday Arabic without commercial or accounting jargon. Avoid words like "عميل", "ضريبة", "رقم الفاتورة", or "التاجر". Keep all approved Arabic labels unchanged:
- Home: "الفواتير", "سجّل مدفوعاتك اليومية.", "إضافة فاتورة", "ابحث عن منتج أو فاتورة", "أحدث الفواتير", "مختلطة", "التحليلات"
- Editor: "فاتورة جديدة", "أدخل التفاصيل يدوياً", "تفاصيل الفاتورة", "تاريخ الشراء", "العملة", "المنتجات", "اسم المنتج", "المبلغ", "+ تصنيف", "إضافة منتج", "إرفاق صورة الفاتورة", "اختياري للتوثيق فقط", "إجمالي الفاتورة", "المزيد", "إخفاء", "تحليل الأصناف", "حفظ الفاتورة"

## Components

Component implementations live as individual HTML sticker sheet files in
`components/`. Each file contains the canonical, styled HTML components with
`<!-- COMPONENT: name -->` comment markers. Read each file before use.

- **Button** → `@components/button.html` — `button-primary`, `button-icon`, `button-with-icon`
- **Chip** → `@components/chip.html` — `chip-action`, `chip-input`, `chip-with-icon`
- **Input Field** → `@components/input-field.html` — `input-field-text`, `input-field-icon`
- **List** → `@components/list.html` — `list-single`, `list-two-line`, `list-leading-icon`, `list-trailing-action`, `list-interactive`, `list-interactive-2`
- **Searchbar** → `@components/searchbar.html` — `searchbar-standard`, `searchbar-with-suggestions`

## Do's and Don'ts

- **Do** use `dir="rtl"` on `<html>` and align Arabic labels to the physical right, monetary amounts to the physical left.
- **Do** preserve all approved Arabic labels verbatim.
- **Do** keep the Invoice Editor as one continuous canvas without enclosing sections, totals, or analysis rows in cards, boxes, or horizontal dividing lines.
- **Do** use `tabular-nums` for all monetary amounts, dates, and percentages.
- **Don't** wrap every invoice on Home in a heavy card or add borders/dividers between rows.
- **Don't** add merchant names, invoice numbers, quantity, unit price, tax, discount, or OCR extraction copy.
- **Don't** show receipt-documentation status on Home unless a receipt image is actually attached.
- **Don't** open a modal, bottom sheet, or popup for the spending analysis; expand it inline directly beneath the total.
