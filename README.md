# VRM Mate (scaffold)

A free, open-source-stack starting point for a Desktop-Mate-style floating
3D character on Android. Not a finished app — a working skeleton you (or I,
in follow-up messages) can build out further.

## What it does right now
- Pick any `.vrm` file from your device storage (VRM is glTF-binary under
  the hood, so Filament's loader reads it directly).
- Shows it in a small always-on-top floating bubble over other apps.
- Drag it around the screen; tap it for a quick bounce reaction.
- Runs as a foreground service so it survives you switching apps.

## Battery-saving choices (vs. a typical always-rendering desktop pet)
- Renders on a plain timer, not every display vsync: ~10 fps while idle,
  ~30 fps only while you're actively touching it.
- Rendering fully stops when the screen is off (screen on/off receiver).
- No physics simulation loop — idle motion is one cheap `sin()` wave, not a
  running physics engine.

## Jiggle physics (NEW)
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
- Filament's exact API can shift between versions; if `1.51.5` fails to
  resolve or a method signature has moved, check Filament's GitHub releases
  for the closest current version and swap it into `app/build.gradle.kts`.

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
- `app/build.gradle.kts` — dependencies (Filament)
- `app/src/main/AndroidManifest.xml` — permissions
