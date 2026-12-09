# Wearsic design tokens for Figma

A small development plugin that installs the app's real color and type tokens
as Figma styles. Design on a 240 × 240 frame (44 mm round) and the names and
values line up with the Kotlin theme.

## Install

1. Open Figma Desktop. The plugin API doesn't work in the browser.
2. Go to **Plugins → Development → New plugin…**
3. Pick **Link existing plugin** and select this folder (`figma-plugin/`, the
   one with `manifest.json` in it).
4. It now shows up under **Plugins → Wearsic Design Tokens**.

## Commands

| Command | What it does |
|---|---|
| **1 · Install Wearsic color styles** | Creates or updates paint styles for the full palette: background, surfaces, primary/secondary/tertiary roles, accents, status colors. Names match the Kotlin tokens. |
| **2 · Install Wearsic text styles** | Creates or updates text styles for the Display, Title, Body and Label ramp. |
| **3 · Build starter screens** | Adds a page with a 44 mm Home frame and a Now Playing frame, using the styles above. |

## Designing for the watch

The frame is 240 × 240 px, which is the 44 mm round viewport. Keep interactive
controls inside the middle ~180 px vertical band; the curved edges will clip
them. Touch targets should be at least 44 px.

Use the installed styles rather than raw hex values. If the tokens change
after a design review, updating the styles re-skins your artboards.

## Where the tokens come from

| Figma style prefix | Android source |
|---|---|
| `Wearsic/...` colors | `app/src/main/java/com/wearsic/app/ui/theme/FlagshipTheme.kt` (`FlagshipColors`, the shipped dark palette) + per-screen accents in `Color.kt` |
| `Wearsic/...` text | `app/src/main/java/com/wearsic/app/ui/theme/Type.kt` |
| Dimensions (JSON) | `app/src/main/java/com/wearsic/app/ui/theme/WearsicDimens.kt` |

Raw copies live in `tokens/colors.json`, `tokens/typography.json` and
`tokens/dimensions.json`.

## From design to code

When a design is approved:

1. Colors: update the hex values in `Color.kt`, keeping the names.
2. Typography: update sizes and weights in `Type.kt`.
3. Layout or component changes: annotate the design (or send us the names) and
   we'll do the Compose side.

Style names stay stable across plugin runs, so swapping values won't break
existing artboards.
