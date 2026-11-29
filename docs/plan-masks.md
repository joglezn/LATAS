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

## Dependency (checked, not yet added)
- `com.google.mediapipe:tasks-vision:0.10.29` (Apache-2.0) + `tasks-core:0.10.29`. Pinned on purpose: 1.x pulls Kotlin 2.x libraries and LiteRT-LM (+38 MB of native code) that this project (Kotlin 1.9.20) should not take.
- arm64 native code: one `libmediapipe_tasks_vision_jni.so`, about 10 MB, **16 KB aligned (0x4000)** (checked on the AAR). The AAR itself is about 18 MB.
- The POM says to see Google's privacy notice for MediaPipe Tasks: read it and say in PRIVACY.md and in the Play data-safety form whatever it says before shipping (to check: whether the library sends any telemetry).
- Models are `.tflite` files downloaded on demand like the other models (not in the APK). To check before using each: its model card and licence.

## Not promised
- Pasting does not relight the object (shadows, reflections), so it can look cut out.
- The mask says where the change happens, not whether the model draws it well.
- DeepLab knows 20 classes; other objects rely on "main subject".

## Phases
1. Add the dependency; mask provider (selfie multiclass, DeepLab, main subject); composition (keep / only); commands in both modes and both editions.
2. In the in-app chat: tap to select and a brush editor.
3. Tune: edge feather, light blend pass, protecting the face.

## Check on a phone
Edges, halos, speed of the segmenter, memory with the image model loaded, results on a car, a person, a camera.
