# VRM Mate (scaffold)

A free, open-source-stack starting point for a Desktop-Mate-style floating
3D character on Android. Not a finished app — a working skeleton you (or I,
in follow-up messages) can build out further.

## What it does right now
- Pick a `.vrm`, `.glb`, `.gltf`, `.obj`, or `.stl` file from your device
  storage. VRM/GLB load directly through Filament; OBJ and STL get
  converted into a tiny synthetic GLB in memory first (see "3D format
  support" below).
- Shows it in a small always-on-top floating bubble over other apps.
- Drag it around the screen; tap it for a quick bounce reaction.
- Runs as a foreground service so it survives you switching apps.

## Battery-saving choices (vs. a typical always-rendering desktop pet)
- Renders on a plain timer, not every display vsync: ~10 fps while idle,
  ~30 fps only while you're actively touching it.
- Rendering fully stops when the screen is off (screen on/off receiver).
- No physics simulation loop — idle motion is one cheap `sin()` wave, not a
  running physics engine.

## 3D format support
`ModelImport.kt` handles format detection and conversion:
- **.vrm / .glb** — passed straight to Filament, no conversion needed.
- **.gltf** (JSON, not binary) — passed through best-effort; if it
  references external `.bin`/texture files by relative path, those won't
  resolve from a plain content Uri, so prefer `.glb`/`.vrm` where possible.
- **.obj** — parsed by hand (`v`/`vn`/`f` lines, n-gon faces fan-triangulated),
  then packed into a minimal valid GLB with one default gray material.
  Geometry only — a companion `.mtl` file's colors/textures are not read.
- **.stl** — both binary and ASCII STL are detected and parsed, using each
  triangle's provided facet normal. Geometry only, no color (STL has no
  real material concept anyway).

**Not supported, and realistically out of scope for this project:** FBX,
USDZ, Collada (.dae), Blender's native format, 3DS, and similar. Those use
complex, often proprietary binary layouts that need a full importer library
(e.g. Assimp) to read correctly — integrating and properly testing one of
those is a much bigger undertaking than this scaffold. The practical path
for those: convert to `.glb` or `.obj` first using a free tool like Blender
(File → Export → glTF 2.0), then load the converted file here.

OBJ/STL conversion also fully expands every triangle into unique vertices
(no vertex sharing/indexing), which is simple and robust but means a very
large mesh (hundreds of thousands of triangles) will use noticeably more
memory than an optimized glTF of the same model — fine for typical
character-sized models, worth knowing for huge scans.

## It talks back now (inspired by Project Riko)
Taking inspiration from [rayenfeng/riko_project](https://github.com/rayenfeng/riko_project)
(MIT-licensed) — a desktop VRM companion that reacts and chats instead of
just sitting there. `CompanionVoice.kt` adds a lightweight, fully offline
version of that idea:
- Tap the mate → a speech bubble shows a short line, spoken aloud via
  Android's built-in `TextToSpeech` (no API key, no network, no cost).
- Occasional unprompted "idle chirps" (roughly every 3–7 minutes, and even
  then only part of the time) while the screen is on, so it feels a little
  alive without being chatty or hurting battery.
- The bubble follows the mate while you drag it around.

**What this is NOT** — Riko's real feature is an LLM-driven conversation
with proper voice synthesis; this version uses a small hardcoded list of
canned lines (`CompanionVoice.kt`, `TAP_LINES`/`IDLE_LINES`) and the
device's default TTS voice. Wiring this up to an actual LLM API for live
generated responses is the natural next step if you want the "real" Riko
feel — that needs a network call and (for a hosted model) an API key,
which is a deliberate scope line for this pass.

## Jiggle physics
`SpringBoneSystem.kt` reads the VRM spring bone extension straight out of the
`.vrm` file (supports both VRM 0.x `secondaryAnimation.boneGroups` and VRM 1.0
`VRMC_springBone`), matches each chain's bone names to Filament's loaded
entities, and simulates them every frame with a verlet-style integrator:
inertia + stiffness pulling back to rest pose + drag damping + gravity, with
a rigid-length constraint per segment. Hair, ribbons, skirts etc. that the
model's creator rigged with spring bones should now sway and jiggle.

Known simplifications in this implementation:
- **No collider support.** VRM lets you define capsules/spheres (e.g. the
  body) that spring bones should bounce off of — not implemented, so hair
  can clip through the body in extreme poses.
- VRM 1.0 allows per-joint stiffness/drag/gravity overrides within one
  chain; this uses the first joint's values for the whole chain.
- The chain's tip bone has no real "child" node, so it gets a synthetic
  target extrapolated from its own rest offset — a common approximation,
  not a spec-exact one.
- If a model's bones in the spring bone data are unnamed in the glTF node
  list, those chains can't be matched and will silently do nothing (no
  crash, just no jiggle on that chain).

## Known limitations (read before judging the visuals)
- **No toon shading.** VRM models are normally shaded with the "MToon"
  anime-style shader. Filament doesn't know about it, so the model renders
  with standard PBR (photorealistic-style) materials instead — it'll look
  more "plastic 3D" than "anime" until a custom shader is added.
- **No blink/expression blendshapes wired up yet** — only a translate/scale
  "bounce" reaction is implemented.
- Filament's exact API can shift between versions; if `1.71.4` fails to
  resolve or a method signature has moved, check Filament's published
  Maven Central listing for the closest current version and swap it into
  `app/build.gradle.kts` (all three `filament-*` artifacts must use the
  *same* version number — they're released as a matched set).

## Setup
1. Open this folder in Android Studio (Koala+ recommended).
2. Let Gradle sync — first sync will download Filament's native libraries.
3. Run on a device/emulator with Play Store services (overlay permission
   dialog needs it) — minSdk 26.
4. In the app: pick a `.vrm` file → grant the overlay permission → Start.

## Natural next steps
- Add a `res/raw/tap.ogg` sound and play it via `SoundPool` in `onTapped()`.
- Wire real VRM blendshapes (blink/smile) if the model has them, via
  Filament's `renderableManager.getMorphTargetNames()`.
- Add a settings screen for bubble size, idle/active frame rate, and
  "pin to corner" vs. free drag.
- If toon shading matters a lot visually, that's the single highest-value
  next step: a custom Filament `Material` approximating MToon's cel shading.

File map:
- `app/src/main/java/com/example/vrmmate/MainActivity.kt` — setup screen
- `app/src/main/java/com/example/vrmmate/OverlayService.kt` — the floating renderer
- `app/src/main/java/com/example/vrmmate/SpringBoneSystem.kt` — jiggle physics
- `app/src/main/java/com/example/vrmmate/ModelImport.kt` — OBJ/STL → GLB conversion
- `app/src/main/java/com/example/vrmmate/CompanionVoice.kt` — speech bubble + TTS (Riko-inspired)

## App icon
Added a real launcher icon (`app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`
+ `drawable/ic_launcher_foreground.xml`) — a plain vector-drawn purple circle
with a simple face, no image assets needed. It was simply never added in the
initial scaffold (left out at the time purely to dodge a missing-resource
build error). Purely a generic placeholder mark — swap the foreground vector
and background color for real branding whenever you have it.

## Automated screenshots
`.github/workflows/screenshots.yml` boots a headless Android emulator in CI
and runs `app/src/androidTest/.../ScreenshotTest.kt`, which isn't a
correctness test — it exists purely to capture real on-device screenshots
automatically instead of by hand: one of the setup screen, one of the
floating overlay bubble itself (granting the overlay permission non-
interactively via `adb shell appops set ... SYSTEM_ALERT_WINDOW allow`,
since there's no way to click through that permission dialog headlessly).
Runs on every push to `main`, or manually via the Actions tab's "Run
workflow" button; screenshots land as a downloadable `app-screenshots`
build artifact on the workflow run.

Known limitation: the floating-mate screenshot uses a plain inline
placeholder cube (hardcoded OBJ text in the test), not a real VRM
character, since no sample model ships with the repo — it's there to prove
the overlay/rendering pipeline actually works on-device, not to show off a
particular model's look.

## CI fix (packaging issue)
The repo had `.github/workflows/publish.yml` and `label.yml` — these look
like GitHub's auto-suggested templates from creating a release/PR, not
something that fits an Android app:
- There was no committed Gradle wrapper (`gradlew`, `gradle/wrapper/...`),
  so any `./gradlew ...` step failed immediately with
  `./gradlew: No such file or directory`. Fixed by committing a real
  wrapper (pinned to Gradle 8.7, which matches AGP 8.5.0 in
  `build.gradle.kts`).
- `publish.yml` ran `./gradlew publish` — a Maven-publish task, which
  doesn't apply here (this is an Android app, not a library meant to
  publish to a package registry). Replaced it with a workflow that builds
  the debug APK and attaches it to the GitHub release instead, which is
  the thing you'd actually want from a release on this kind of project.
- `label.yml` referenced a `.github/labeler.yml` config that didn't exist,
  which would've failed the same way on the next PR. Added a minimal one.
- `app/build.gradle.kts` — dependencies (Filament)
- `app/src/main/AndroidManifest.xml` — permissions
