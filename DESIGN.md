---
name: GameHarness — Hearth
description: Matte deepslate controls and warm oak thoughts around the actual game.
colors:
  deepslate: "#1d2426"
  panel: "#262f31"
  bevel-light: "#3b4749"
  bevel-dark: "#121819"
  cream: "#f1e8d3"
  muted: "#9aa59f"
  gold: "#f4b942"
  gold-dark: "#a8741a"
  gold-ink: "#2a1a00"
  selected: "#463a1e"
  selected-ink: "#ffe3a1"
  oak: "#2c2822"
  oak-light: "#4a4134"
  thought: "#d1c5af"
  timestamp: "#b6a281"
  teal: "#4bb5a7"
  live: "#ff756a"
  error-text: "#ff8a7e"
typography:
  headline: {fontFamily: '"Nunito", system-ui, sans-serif', fontSize: "34px", fontWeight: 800}
  title: {fontFamily: '"Nunito", system-ui, sans-serif', fontSize: "26px", fontWeight: 800, lineHeight: 1.2}
  body: {fontFamily: '"Nunito", system-ui, sans-serif', fontSize: "15.5px", fontWeight: 600, lineHeight: 1.45}
  label: {fontFamily: '"Nunito", system-ui, sans-serif', fontSize: "15px", fontWeight: 800}
  measurement: {fontFamily: '"Pixelify Sans", monospace', fontSize: "22px", fontWeight: 500}
  caption: {fontFamily: '"Nunito", system-ui, sans-serif', fontSize: "clamp(20px,1.7vw,34px)", fontWeight: 700, lineHeight: 1.36}
spacing:
  workspace: "24px"
  compact-workspace: "18px"
  control-gap: "10px"
  path-gap: "8px"
components:
  button-neutral: {backgroundColor: "#33403f", textColor: "{colors.cream}", typography: "{typography.label}", padding: "9px 16px"}
  button-neutral-hover: {backgroundColor: "#3b4a49"}
  button-selected: {backgroundColor: "{colors.selected}", textColor: "{colors.selected-ink}"}
  button-start: {backgroundColor: "{colors.gold}", textColor: "{colors.gold-ink}", padding: "16px", width: "100%"}
  button-stop: {backgroundColor: "#6b2a26", padding: "12px", width: "100%"}
  button-stop-armed: {backgroundColor: "#a8332b"}
  input-text: {backgroundColor: "#161c1e", textColor: "{colors.cream}", padding: "9px 12px"}
  thoughts: {backgroundColor: "{colors.oak}", textColor: "{colors.thought}", typography: "{typography.body}", padding: "16px 18px 12px"}
  goal-selected: {backgroundColor: "{colors.selected}", textColor: "{colors.selected-ink}", padding: "12px 16px"}
  continued: {backgroundColor: "#31443f", textColor: "#c3dfcf", padding: "2px 7px"}
  inventory-slot: {backgroundColor: "#8b8b8b", width: "48px", height: "48px"}
---
# Design System: GameHarness

## Overview
**Creative North Star: "Hearth"**

The game supplies the imagery. Matte deepslate frames the read-only player.
Oak separates the model's words from measurements and verified results.
See [styles.css](web/src/styles.css) for bevels and responsive overrides
and [main.ts](web/src/main.ts) for view states and keyboard controls.

**Key Characteristics:**
- Dominant game view with a narrow operator rail.
- Gold current progress, teal completed progress, warm oak thoughts.
- Sharp-edged controls with visible keyboard focus.

## Colors
The tokens above describe the desktop renderer at its default size.

### Primary
- **Gold:** Start run, Latest, focus, selection outlines, current milestones and replay markers. Use gold ink on solid gold.
- **Selected / Selected Ink:** selected goals share a brown fill and pale gold text.

### Secondary
- **Teal:** progress connectors and ready checks. Reached steps keep muted labels.
- **Live:** the red Live label accompanies a red square. Use error text for failures and failed checks.

### Neutral
- **Deepslate / Panel:** workspace and raised surfaces. Keep the subtle grain behind the controls.
- **Cream / Muted:** primary text and supporting metadata.
- **Oak / Oak Light:** thought surfaces and their upper bevel. Use the warmer thought and timestamp colors for recorded entries.

### Named Rules
**The Progress Rule.** Give each frame an accessible state: reached, current or not observed.
Mark the current step with `aria-current="step"`. Color alone must not carry progress.

## Typography
The renderer bundles Nunito (Latin and Cyrillic) and Pixelify Sans (Latin).

### Hierarchy
- **Headline / Title:** launcher and dialog headings. The operator goal uses 28px/1.2 at weight 800.
- **Body / Label:** recorded thoughts and standard buttons. Metadata is generally 14px.
- **Measurement:** header clock. Use 14px for feed timestamps, 16px for replay time, 20px for inventory counts and 17px for the Crafting label.
- **Caption:** cap Presentation text at 34vh and scroll longer captions internally.

## Layout
[Electron](desktop/main.cjs) requests a 1440×900 window with a 1000×650 minimum. CSS breakpoints use the viewport.

The launcher centers a panel up to 740px wide with three columns of goals.
Under the 60px header, the operator grid uses `minmax(0,1fr) 320px` with `workspace` padding and gap.
Place the model feed 20px below the player.
The rail holds the goal, plan or milestones, vitals, inventory access, mode and run controls.

Dialogs use 24px padding and leave at least 40px total clearance on each axis.
Replay has its own 270px rail. Width and height rules can apply together:

| Viewport | Changes |
| --- | --- |
| Width ≤1150px | Use `compact-workspace` padding and gap, a 270px operator rail and a 240px replay rail. |
| Height ≤760px | Use a 52px header, 16px workspace padding, 18px gap and denser controls. Dialog padding drops to 18px and vertical clearance to 24px. |
| Width ≤800px | Stack both layouts, allow scrolling, wrap the header at a minimum height of 60px and use two goal columns. |

**Present** replaces the header and rail with a compact path and vitals at the top of the game.
Put the live or most recent model caption below the path, clear of the hotbar. Support in-window presentation if fullscreen fails.

## Elevation & Depth
Light falls on the upper left of raised panels and the lower right of recessed fields.
The player has only an upper-left bevel inside its 2px dark outline. Presentation keeps the oak bevel
on captions but only outlines the path and vitals. Avoid offset shadows.

## Shapes
Keep corners square and sprites pixelated. Start run has a deeper 3px bevel.
Space inventory slots on a 54px grid inside the 528×498px board.

## Components
**Launcher.** Mark selected goals with `aria-pressed`. Keep selection distinct from keyboard focus.
Show Model, Reasoning and one line naming who receives gameplay data.
Keep the effective context limit, Wiki access and saved observations in a collapsed **Options** disclosure. Keep both choices separate and off by default.
The last row pairs Beat Minecraft with Custom goal.
Pair the selectors on desktop and stack them on narrow screens. Explain
blockers beside **Start run**.

**Buttons.** Use neutral buttons for navigation and gold for Start run (22px/800).
Hover changes the neutral fill; pressing an enabled button reduces brightness to 90%.
Disabled buttons use half opacity except for thought entries.
**Stop run** turns brighter red and reads **Stop? Confirm**. Press again within three seconds to stop or Escape to disarm.

**Dialogs.** Settings, Inventory, History and replay use native modals with a dark backdrop, a labelled heading and Close.
Contain focus, preserve inputs across updates and return focus on dismissal. Escape closes the dialog.
Use labelled native fields, recessed selects and gold checkbox and range accents.
Pair readiness symbols with screen-reader text. Announce status changes and errors separately.

**Player.** Fit the entire image in the 16:9 frame. Distinguish waiting for video from a stale frame.
Offer **Reconnect video** for a lost stream. In Presentation, reveal Exit on hover or focus; Escape also returns to the operator view.
End cards show the result and observed milestone count over the game. Offer continuation only for eligible runs.
On a model outage, distinguish saving, saved with or without context, and failed saves.
Use **Reconnect** for a saved network interruption. Keep retry available after a failed
connection check. Let the card grow with the page on narrow screens.

**Plan.** Keep branches in place as their actions change. Use text as well
as color to distinguish queued, active, finished, blocked and cancelled work.
Expand opens the same plan in a dialog. Scrubbing replay must not reveal a
later outcome early. A completed branch never awards a verified goal.

**[Milestones](web/src/milestones.ts).** Keep observed steps after items are consumed. A later item never fills gaps in earlier observations.
Only supervisor verification completes the final step or earns **Goal verified**.
Use 40px frames in the operator rail, 34px in replay and 30px in both on short screens.
Presentation uses 38px frames, reduced to 27px at the narrowest breakpoint.

**Inventory and vitals.** **E** toggles the read-only inventory. Label main, hotbar, armor and offhand slots. Show counts above one.
Without slot data, disable Inventory; if already open, show **Inventory unavailable**.
Show the 2×2 inputs and result only when reported. Otherwise show **Crafting unavailable**.
Missing health or food reads **Unknown**. If [item artwork](web/src/art.ts) is missing,
show a two-letter tile with the item name as its accessible label. The slot is still occupied.

**[Model thoughts](web/src/components.ts).** Keep timestamps in a separate column.
A live entry uses 17px cream text at weight 700 and a caret. Replay highlights the current entry at weight 800 and dims future entries.
Keep disabled seek text at full opacity. Scrolling away pauses automatic scrolling.
**Latest** beside the heading resumes it at the live end or current replay entry.

**[History](web/src/history.ts) and [replay](web/src/replay.ts).** Group runs by day, separate rows with bevel-light rules and mark continuations **Continued**.
Retain seconds in durations under an hour. With known timing, the scrubber and thought markers seek through the recording.
Without a recording, the timeline remains available. If video timing is unknown, use native playback controls,
disable timeline seeking and leave vitals unknown.

## Do's and Don'ts
### Do:
- **Do** use Nunito for ordinary text and Pixelify Sans only for measurements and native inventory labels.
- **Do** retain the gold `3px` focus outline with `2px` offset, including on compact controls.
- **Do** load [Minecraft artwork](src/server/game-art.ts) from the user's installed client for local display only.
- **Do** disable animation and transitions under reduced motion; retain visible borders in forced colors.
### Don't:
- **Don't** replace the sharp deepslate/oak construction with rounded dashboard cards, glass or soft ambient shadows.
- **Don't** add torches, avatar previews, fabricated inventory contents or simulated gameplay.
- **Don't** bundle Minecraft textures or publish private gameplay imagery as design assets.
