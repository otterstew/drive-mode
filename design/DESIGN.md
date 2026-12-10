# Wave — Murmur's design language

Murmur was called Drive mode until 9 Dec 2026. The repo, the Android package
(com.thewishingstream.drive) and the drivemode:// links keep the old name, so
that updates still install over the old app.

**What it is for.** A voice assistant you glance at while driving. Later it
might become a home hub, or something you talk to while walking. The drive
screen has no words, and settings are for the kerb, not the road.

**The feeling.** Friendly and alive, but subtle and unobtrusive. The app's
voice is drawn as a voice wave, and that wave is the whole drive screen.

## The look in six rules

1. **The wave is the app.** Five rounded bars, centred, on a plain ground.
   The same five bars are the icon, the notification glyph and the gate.
2. **Each state moves differently**, so a glance is enough:
   off = five still dots · waiting for its name = dots rolling gently ·
   hearing you = indigo bars jumping with your voice · thinking = a ripple
   travelling along · talking = ink bars swaying.
3. **The mic line.** A thin indigo line along the top edge whenever the
   microphone is on, readable from the corner of an eye.
4. **One indigo.** The wave, the mic line, the one primary button and
   "Done". Everything else is ink on mist.
5. **Sora for everything**, semibold for headings and buttons, regular for
   the rest. No serif and no mono.
6. **Flat and soft.** White rows on a misty ground, 10px corners, no
   borders, no shadows. Dark mode is a deep night blue, never pure black.

## Tokens

| Token | Light | Dark | Use | Contrast |
|---|---|---|---|---|
| `--bg` | #eef0f5 | #0f111a | ground | |
| `--surface` | #ffffff | #171a26 | panels, rows | |
| `--surface-2` | #e2e5ee | #1f2230 | fields, secondary buttons | |
| `--line` | #dde1ea | #242838 | hairlines (decoration) | |
| `--ink` | #141824 | #e8eaf3 | text, the talking wave | 15.5:1 / 15.7:1 |
| `--ink-2` | #525a6e | #a1a7ba | secondary text | 6.0:1 / 7.9:1 |
| `--ink-3` | #646b7e | #8a90a3 | faint text | 4.7:1 / 5.9:1 |
| `--accent` | #5b5bd6 | #9697ff | wave, mic line, primary | 4.7:1 / 7.3:1 |
| `--accent-text` | #4a4ac0 | #9697ff | links, "Done", headings' accent words | 6.1:1 / 7.3:1 |
| `--accent-tint` | #e4e4fa | #24264a | quiet button hover, notice | |
| `--on-accent` | #ffffff | #0f111a | text on indigo | 5.4:1 / 7.3:1 |
| `--wave-rest` | #7b7fc9 | #585ba3 | the wave when off or waiting | 3.2:1 / 3.1:1 |
| `--ok` `--warn` `--fail` | #1d7a4c #8a5a00 #b3261e | #5fd197 #e9b44c #ff8a80 | signals | ≥4.5:1 |

Type: Sora 400/500/600. Scale `--t-xs` 12, `--t-sm` 13.5, `--t-md` 15,
`--t-lg` 17, `--t-xl` 21, `--t-2xl` 28, `--t-3xl` 36 (px). Space in 4px steps.
Radii: `--r-sm` 8, `--r-md` 10, `--r-lg` 16, and bars fully round.

Android carries the same values in `res/values/colors.xml` and
`res/values-night/colors.xml`, with Sora in `res/font/` (OFL).

## Components

| Need | Web class | Android | Notes |
|---|---|---|---|
| The wave | `.w-wave` + `.is-waiting/.is-listening/.is-thinking/.is-speaking` | `Wave.kt` | Five `<i>` bars. Android drives the bar heights from the mic level. |
| Mic line | `.w-micline` | drawn by `Wave.kt` | 4px, accent, top edge, only while the mic is on. |
| App bar + Notes mark | `.w-bar`, `.w-home`, `.w-title` | none (the drive screen has no chrome) | The mark goes back to Notes (family thread). |
| Panel / row | `.w-panel`, `.w-row`, `.w-done` | `step()` rows | "Done" in indigo on the right; what to do in ink-2 below. |
| Buttons | `.w-btn`, `--primary`, `--quiet`, `--danger`, `--block` | `button(primary)` | 48px tall. One primary per screen. |
| Icon button | `.w-iconbtn` | | 44×44 with an `aria-label`. |
| Fields | `.w-field` (input and select), `.w-label` | `field()`, `label()` | Filled, no border at rest, indigo edge on focus. |
| Segmented choice | `.w-seg` | radios tinted indigo | `aria-pressed` on the chosen one. |
| Gate (first run) | `.w-gate` | Settings opens itself | Low on the screen, with the wave above the title. |
| Notice, toast | `.w-notice`, `.w-toast` | Android toasts | |

Not used, so not built: tabs, tables, sheets, an add button. The app has one
screen and Settings.

Accessibility: the drive screen is one big tap target ("Talk to drive mode")
and a long press opens Settings. The wave is `aria-hidden` on the web, where
the heading and button label say the state. Focus rings are 2px indigo, taps
are at least 44px, and reduced motion slows the wave down rather than
stopping it, because its movement carries the state.

## Layout

Phone first, 16px gutter, no sideways scroll. On the web, the talk button
fills the lower part of the screen within thumb reach, with Stop and End
below it. On Android the drive screen is the wave alone; Settings is one
column of rows.

## Words

British English, sentence case, plain verbs. Dates: "Wednesday 9 Dec" on the
dateline, "7 Dec 2026" in full. No words on the Android drive screen except the
stop reminder while the mic is on.

## Never

- The orb and Otter's greige and ochre (retired 9 Dec 2026).
- A character face (direction A) or a bottom-edge glow (direction C), which
  he turned down for this app.
- The generic Claude look: cream and terracotta, Inter or Fraunces, uppercase
  mono eyebrows, borders round every card.

## Before calling it done

- [ ] Light and dark, at 390px.
- [ ] All five wave states are told apart at a glance, with no words.
- [ ] Contrast ≥4.5:1 for text, ≥3:1 for the resting wave.
- [ ] Sora loads (web) / is bundled (Android).
- [ ] One primary action per screen.
- [ ] Every value comes from a token (web) or `colors.xml` (Android).

## The family thread

Agreed 9 Dec 2026 and shared by every app: the same token names, Phosphor
icons at the app's own weight (Wave uses regular), "7 Dec" / "7 Dec 2026"
dates, a Notes mark top-left on the web page, and home-screen icons on one
grid (a rounded square in the app's colour with one glyph). Each app keeps
its own hue. Wave's is indigo, which sits between Trips' marine blue and
Notes' teal on one side and Health's sunrise on the other.

## Decisions

- 9 Dec 2026, brief: mostly glanced at while driving, maybe a home hub or a
  walking companion later. Subtle and unobtrusive, friendly and alive. Not
  keen on the circle. The icon should be a voice wave. The name "Jarvis"
  may change.
- 9 Dec 2026: three directions shown (A Buddy, a character with eyes;
  B Wave; C Glow, light rising from the bottom edge). He chose **B**.

## Changelog

- v1.0.2, 9 Dec 2026: the app is renamed Murmur (his choice, from Wren, Hum,
  Murmur, or keeping Drive). Settings ends with the version, e.g. "Murmur 1.10
  (14)", in ink-2. Android 1.10.
- v1.0.1, 9 Dec 2026: while the mic is on, the Android drive screen shows a
  quiet "Stop listening" button near the bottom (ink-2 on surface-2, pill,
  48dp) with "or say “<name>, stop listening”" (the name is Marvin since 1.12) under it in ink-3. These are
  the only words on the drive screen, and they're gone when it's off
  (his ask: a reminder of how to stop it).
- v1.0, 9 Dec 2026: created. Web page and Android 1.9 restyled, with a new
  icon (adaptive, themed and notification).
