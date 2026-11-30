# Plan: masks for photo editing

Goal: edit part of a photo without changing the rest, or keep an object and change what is around it.
"Put this car on a mountain" (keep the car, new surroundings); "make this person strong" (change the body, keep face and background).
Today a photo goes through img2img as a whole, so `--strength` changes everything at once: too low and nothing happens, too high and the subject is lost.

## Idea: compose in pixels
No change to the image engines (CPU, GPU, NPU). A mask is a grey picture the size of the photo (white = selected).
- **Keep** (move the object): regenerate the whole picture with the new surroundings (high strength), then paste the original object back using the mask with a feathered edge. Optional light img2img pass at low strength to blend light and colour.
- **Only** (edit a region): regenerate the picture, then keep the new pixels only inside the mask; outside it everything is the original. Face protection (`FaceKeep`) can be subtracted from the mask.

## Where the mask comes from
- **Automatic (both editions, Telegram and in-app chat):** MediaPipe image segmenter on the phone.
  - person parts: selfie multiclass model (face skin, body skin, clothes, hair);
  - objects: DeepLab V3 (20 classes: person, car, bus, bicycle, motorbike, aeroplane, boat, train, cat, dog, horse, cow, sheep, bird, bottle, chair, sofa, table, plant, tv);
  - anything else (a camera, a lamp): "main subject" with the interactive segmenter pointed at the centre of the photo, or at a point found by the vision model.
- **By hand (in-app chat, later):** tap on the object (interactive segmenter) and a brush to add or remove parts.
- Commands (draft): `--keep car`, `--only body`, `--only clothes`, `--keep subject`; in the chat the same, plus tap/brush.

## Dependency (added)
- **MediaPipe Tasks is NOT used.** Its privacy notice says the Tasks APIs send performance and usage metrics to Google (app id and version, inference counts, hardware), and the developer must get the user's consent. That contradicts "nothing leaves the phone" in PRIVACY.md and would change the Play data-safety form.
- Used instead: `com.google.ai.edge.litert:litert:1.4.1` (Apache-2.0), the plain TensorFlow Lite runtime. Only dependency: `litert-api`. One native library for arm64, `libtensorflowlite_jni.so`, 4.3 MB, **16 KB aligned** (checked). Version 2.x was rejected: it pulls Kotlin 2 libraries, Guava and Play AI delivery. A static scan of the library found no network endpoints (a telemetry-profiler hook exists, but it is only a callback that is not set).
- The three `.tflite` models are Google's MediaPipe models, downloaded on demand from `storage.googleapis.com/mediapipe-models/` (not in the APK), SHA-256 pinned in `PhotoMask.kt`. Their input and output shapes were checked by running them in Python before writing the Kotlin: selfie multiclass 256x256x3 (0..1) -> 6 classes; DeepLab V3 257x257x3 (-1..1) -> 21 classes; MagicTouch 512x512x4 (RGB 0..1 + a disk at the chosen point) -> 1 mask.
- **Licence of the model files: NOT confirmed.** The model cards could not be read from here. Read them before the first release. If any is not Apache-2.0 or similar, replace that model (candidates with known licences: TensorFlow DeepLab, U2-Net).

## Keep mode details
- The kept object is erased from the picture the model starts from (filled from its surroundings), and its English name (car, person...) plus "duplicate, two copies, clone" goes into the negative prompt. Without this a prompt that names the object ("police car on a mountain") made the model draw a second car next to the pasted one. Turbo models ignore the negative prompt, so for them only the erased start helps.
- Not solved: the kept object keeps its pose, size and perspective from the photo, so it may not fit the new scene (floating, wrong angle). Ideas: `--scale` / `--at` to place it, `--blend`, a lower strength so the scene follows the photo's layout.

## Tested on a phone (Snapdragon 8 Gen 2, NPU XL, police-car photo)
- `--keep` works: no second copy of the object (erased start + negative + the object's name cut out of the text; the result line shows each step), the bands of a wide photo are cut off, the second pass runs, the pasted object keeps its details. `--keep main` recognised the subject ("car") from a zoomed crop.
- Still open: the object keeps its photo pose, size and position, so it can float (no ground under it) or sit across a lane. Describe a surface under it in the text (a road, a ledge), use a strength of 0.65-0.75, or wait for `--scale` / `--at`.
- Quality was judged "similar" to before; subject handling "better". Nothing measured beyond that.

## Other views (`--view`) and mirror (`--flip`)
- `--flip`: the object is mirrored around its vertical axis when pasted.
- `--view`: experimental. The object alone (cut out, centred on grey) is the start of a new drawing at strength 0.9 with a prompt like "front view of <--as>, ... plain grey background"; the new drawing is cut out with the main-subject model and placed with its feet where the old object's feet were, scaled to the old height. It is a NEW object, not a reconstruction: lettering, lights and plates will differ. True novel-view synthesis (Zero123, SV3D) needs models of several GB without a phone build. Geometry checked in a Python simulation; not run on a phone.

## Scale that makes sense (`--ghost`, `--judge`)
The pasted object keeps its photo height while the scene is invented separately, so its size can be wrong for the new perspective. Two experimental, optional helps: `--ghost` (blurred silhouette of the object in the start picture) and `--judge` (the vision model says big/small/ok, the object is rescaled x0.75 or x1.3, up to twice; needs the text model loaded). Neither is checked on a phone. A more reliable fix (segmenting the ground to compute a plausible size) would need a scene-segmentation model.

## Not promised
- Pasting does not relight the object (shadows, reflections), so it can look cut out.
- The mask says where the change happens, not whether the model draws it well.
- DeepLab knows 20 classes; other objects rely on "main subject".

## Status
Phase 1 is written (see git log): masks from names in `/img --keep X` / `--only X` in both editions and both connection modes. Not run on a phone. Lighting is not handled yet (see below).

## Lighting (1 and 2 done)
Done: colour match (weak Lab transfer) and a soft contact shadow, both only with `--keep` (`--raw` turns them off); the maths was checked in a Python port (Lab round trip exact; a simulated composite and shadow looked right). Not seen on a phone.

`--blend` is now automatic with `--keep` (strength 0.4, then 60 % of the original object comes back; `--noblend` skips it; default strength with --keep is 0.75). Not seen on a phone; it doubles the time.

`--scale` and `--at` (place the kept object) are written; the geometry was checked in a Python simulation, not on a phone.

Still to do, in order:
Options, cheapest first: (1) colour match of the pasted part to the new surroundings (Reinhard in Lab); (2) a soft contact shadow under the kept object; (3) `--blend`: one more img2img pass at low strength (0.2-0.35) over the composite so the model harmonises light and edges; (4) the same pass only in a thin ring around the mask edge.

## Phases
1. Add the dependency; mask provider (selfie multiclass, DeepLab, main subject); composition (keep / only); commands in both modes and both editions.
2. In the in-app chat: tap to select and a brush editor.
3. Tune: edge feather, light blend pass, protecting the face.

## Check on a phone
Edges, halos, speed of the segmenter, memory with the image model loaded, results on a car, a person, a camera.
