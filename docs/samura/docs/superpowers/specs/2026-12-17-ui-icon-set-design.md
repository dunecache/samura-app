# UI icon set — design

- **Status:** Draft for owner approval (nothing built until approved)
- **Date:** 2026-12-17
- **Scope:** Product UI in `app/app` (`HomeActivity`, home layout) — in-app button and control icons only

## Intent and why

Today the product UI uses Unicode glyphs as icons (`≡`, `↑`, `■`, `☆`/`★`, `›`/`⌄`, `↓`, `●`, `+`). They inherit the device font, so weight, size, baseline and optical centering vary and read as thin and inconsistent. Replace them with a small, deliberate vector icon set that matches the existing Quiet Terminal palette and type weight.

## Goals

- All in-app control icons come from one set with the same grid, stroke weight, caps and optical size.
- Icons tint from the existing tokens (`samura_ink`, `samura_mute`, `samura_leaf`, `samura_clay`, `samura_bad`), keeping current state colors.
- Each icon sits inside the existing 44dp touch target and is optically centered.
- Content descriptions stay accurate (icon-only buttons keep TalkBack labels).

## Non-goals

- Launcher / app icon, notification small icon, and upstream Termux screens.
- New visual direction, layout changes, or icon+label redesign beyond the `+` rows.
- Third-party icon libraries or icon fonts.

## Constraints

- Plain framework Views, no new dependencies.
- Build/test in CI only (owner rule).

## Approaches

1. **Hand-drawn vector drawables — CHOSEN.** ~12 XML vectors, no dependency, exact control over weight and style.
2. Material Symbols — fast, consistent, but generic Android look and lighter weight; rejected.
3. Icon font — keeps font-rendering dependence and adds an asset; rejected.

## Design

- Single `24dp` viewport, `2dp` stroke, rounded caps and joins, unfilled paths; icons displayed at `24dp` (full stroke weight) inside existing 44dp targets.
- Drawables ship white and are tinted programmatically from existing color fields; no per-color drawable duplicates.
- Icon inventory replacing current glyphs:
  - Sessions (`≡` → 3-line list)
  - Send (`↑` → up arrow) and Stop (`■` → filled rounded square)
  - Pin (`☆`/`★` → star outline / filled)
  - Expand/collapse (`›`/`⌄` → chevron, rotated or swapped; applied to folds, thought, task, tool, error details, earlier)
  - Jump to latest (`↓ Latest` → down arrow + label)
  - Error marker (`●` → filled dot)
  - Add (`+  Add provider`, `+  New project` → plus icon + label)
- Icon-only buttons become ImageViews (or equivalent); icon+label rows keep TextViews with tinted compound drawables. Builder settles exact view swapping.
- New icons under `app/app/src/main/res/drawable/` named `ic_*` (e.g. `ic_sessions`, `ic_send`, `ic_stop`, `ic_pin`, `ic_pin_filled`, `ic_chevron`, `ic_arrow_down`, `ic_dot`, `ic_plus`).

## Left to the builder

- Final path geometry for each icon and optical-centering offsets.
- Exact view swaps in `activity_home.xml` / `HomeActivity.java` and the pin/chevron state update points.
- Verification via CI build; no local Gradle per owner rule.
