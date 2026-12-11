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
  oak: "#2c2822"
  oak-light: "#4a4134"
  teal: "#4bb5a7"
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
  button-selected: {backgroundColor: "#463a1e", textColor: "#ffe3a1"}
  button-start: {backgroundColor: "{colors.gold}", textColor: "{colors.gold-ink}", padding: "16px"}
  button-stop: {backgroundColor: "#6b2a26", padding: "12px", width: "100%"}
  input-text: {backgroundColor: "#161c1e", textColor: "{colors.cream}", padding: "9px 12px"}
  thoughts: {backgroundColor: "{colors.oak}", padding: "16px 18px 12px"}
  goal-selected: {backgroundColor: "#463a1e", textColor: "#ffe3a1", padding: "12px 16px"}
  continued: {backgroundColor: "#31443f", textColor: "#c3dfcf", padding: "2px 7px"}
  inventory-slot: {backgroundColor: "#8b8b8b", width: "48px", height: "48px"}
---
# Design System: GameHarness

## Overview
**Creative North Star: "Hearth"**

The game supplies the imagery. Matte deepslate frames it; cream text keeps controls readable, and oak separates the model's thoughts from measured game state. Minecraft-native inset bevels and thin dark framing define the material language.

Nunito carries ordinary text. Pixel lettering stays with small measurements and the inventory's native labels. Use runtime Minecraft artwork rather than decorative substitutes; there is no torch motif.

**Key Characteristics:**
- Dominant game view with a narrow operator rail.
- Gold current progress, teal completed progress, warm oak thoughts.
- Sharp-edged controls with visible keyboard focus.

## Colors
Dark stone and oak support cream text; gold marks the next action and current progress.
### Primary
- **Gold:** Start run, selection, current milestones, focus, replay markers and Latest. Gold ink belongs on solid gold buttons.
### Secondary
- **Teal:** completed milestone connectors and ready checks; completed labels remain muted.
### Neutral
- **Deepslate / Panel:** workspace and raised surfaces; bevel light and dark define their edges.
- **Cream / Muted:** primary text and supporting metadata. Thoughts use warm text (`#d1c5af`) and timestamps (`#b6a281`) against oak.
- **Oak / Oak Light:** thought surfaces and their upper bevel; error text is reserved for failures.
### Named Rules
**The Progress Rule.** Pair gold current steps and teal completed connectors with labels and frame states; color alone does not carry progress.

## Typography
**Body / Labels:** self-hosted Nunito, weights 600, 700 and 800. **Measurements:** self-hosted Pixelify Sans, weight 500, with monospace fallback.
### Hierarchy
- **Headline / Title:** launcher heading uses headline; dialog headings use title. The operator goal is 28px/1.2, weight 800.
- **Body / Label:** thought text uses body; standard buttons use label. Metadata is generally 14px, weight 700.
- **Measurement:** header clock uses measurement; feed timestamps are 14px and replay time is 16px. Inventory counts are 20px.
- **Caption:** Presentation uses caption, with a scrollable 34vh maximum height. Ordinary headings remain Nunito.

## Layout
The operator grid is `minmax(0,1fr) 320px`, with workspace padding and gap. A 60px header sits above the 16:9 player and thought feed; the left stack has a 20px gap. The launcher panel is at most 740px wide with a three-column goal grid.

At widths ≤1150px, the rail becomes 270px with compact-workspace padding and gap. Heights ≤760px use a 52px header, 16px workspace padding and denser controls. At widths ≤800px the workspace stacks, navigation wraps, and goals use two columns. Replay uses a 270px rail, reduced to 240px at the width breakpoint, then stacks at the narrow breakpoint.

Dialogs have 24px padding and a 40px viewport allowance; short windows use 18px padding and a 24px height allowance. Presentation places its compact path and vitals near the top edges and its oak caption below the path, leaving the hotbar visible.

## Elevation & Depth
Structural bevels and thin dark outlines define depth. The player frame and Presentation overlays have no external offset casts.

**Shadow Vocabulary:** raised panels use `0 0 0 2px #121819, inset 2px 2px 0 #3b4749, inset -2px -2px 0 #1a2123`; inset fields use `inset 2px 2px 0 #0b0f10, inset -2px -2px 0 #3b4749`. The player frame uses `0 0 0 2px #121819, inset 2px 2px 0 #46585a`. Presentation captions use the oak bevel: `0 0 0 2px #121819, inset 2px 2px 0 #4a4134, inset -2px -2px 0 #1b1814`; path and vitals overlays retain only the 2px dark outline.

## Shapes
Square CSS surfaces and stepped runtime sprites establish the shape language; there is no authored rounded scale. Panel edges are normally 2px bevels; Start run uses a 3px bevel. Inventory slots are 48px squares on a 54px pitch in a 528×498px board.

## Components
- **Buttons — solid, bevelled actions.** Neutral buttons use the recorded padding; hover changes their fill, active applies `brightness(.9)`, and disabled controls use `.5` opacity. Selection uses the gold-brown variant. Start run is gold with 22px/800 text; Stop run is dark red and arms to `#a8332b`.
- **Inputs — recessed native controls.** Text fields use 15px/600 Nunito. Select wrappers use `4px 10px` padding with an `8px 4px` native select inside. Error text uses error-text; checkboxes and replay ranges use gold accents.
- **Navigation / dialogs — familiar controls.** Header navigation reuses neutral buttons with 10px gaps. Native dialogs use a dark `rgba(10,13,14,.78)` backdrop, a labelled heading and Close action. History separates rows with 2px bevel-light rules; Continued is a compact rectangular marker.
- **Thoughts — an oak reading surface.** Warm timestamps sit in a 64px column beside text, separated by 12px; compact layouts use 56px and 8px. Latest sits beside the heading, clear of the scrollable entries, and restores live or current-replay following. Replay seek buttons have transparent backgrounds; disabled seeking retains full text opacity. The current thought uses cream text at weight 800.
- **Advancement path — labelled runtime frames.** Standard frames are 40px squares; the current label is 17px and other labels are 16px. Compact Presentation frames are 38px. Short windows reduce the operator frames to 30px.
- **Inventory — actual slots.** Main inventory, hotbar, armor, offhand and the 2×2 crafting grid use reported slots; counts appear only above one. Omit the avatar. Missing telemetry is a short unavailable state, never invented contents or Unknown slabs.
- **Player / replay — preserve the image.** Contain the actual game at 16:9. Replay pairs a gold native scrubber and thought markers with the shared path and feed; end cards place result text and neutral actions over the game. Durations below one hour retain seconds.

## Do's and Don'ts
### Do:
- **Do** use Nunito for ordinary text and Pixelify Sans only for measurements and native inventory labels.
- **Do** retain the gold `3px` focus outline with `2px` offset, including on compact controls.
- **Do** use runtime-installed Minecraft art with pixelated rendering and preserve the visible game hotbar.
- **Do** disable animation and transitions under reduced motion; retain visible borders in forced colors.
### Don't:
- **Don't** replace the sharp deepslate/oak construction with rounded dashboard cards, glass or soft ambient shadows.
- **Don't** add torches, avatar previews, fabricated inventory contents or decorative status slabs.
- **Don't** bundle Minecraft textures or publish private gameplay imagery as design assets.
