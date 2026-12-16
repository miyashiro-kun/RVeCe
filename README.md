# RVC Voice (Android)

Offline text-to-voice, voice changer and pitch editor using an RVC model exported to ONNX.

## Build on GitHub
1. Create a GitHub repo and fork this folder to the `main` branch.
2. Open **Actions** -> **Build Android APK** (runs on every push, or click "Run workflow").
3. Download the `rvc-voice-release-apk` artifact, unzip, install `app-release.apk`.

## Models needed (ONNX, picked inside the app)
- Your RVC voice model exported to ONNX (inputs: phone, phone_lengths, pitch, pitchf, ds, rnd)
- ContentVec / HuBERT (vec-768-layer-12.onnx for v2, vec-256-layer-9.onnx for v1)
- RMVPE pitch model (rmvpe.onnx)

Set the sample rate field to your model's rate (32000 / 40000 / 48000).

## Screens (Material 3, bottom navigation)
- **Beranda** - hero, shortcuts, model status and the model picker (voice model, HuBERT, RMVPE) + sample rate.
- **Teks** - text to speech page: type text (or tap a sample phrase), set pitch, "Buat suara".
- **Rekam** - voice changer page: tap the mic, live waveform + timer while recording (no time limit), or pick a WAV file.
- **Pitch** - piano-roll pitch editor for the last conversion.
- A mini player (play / stop, waveform, save as WAV) appears after every conversion.
All UI text lives in `app/src/main/res/values/strings.xml`; colours in `colors.xml`.

## Pitch editor
After any conversion the detected pitch appears as a piano roll (grey = original, teal = edited).
- Geser (scroll): pan the timeline. Gambar (draw): paint pitch. Hapus (erase): make frames unvoiced. Pilih (select): drag a range.
- Smooth, Snap notes (auto-tune), Flatten (robotic), +1 / -1 semitone, Undo, Reset.
- Tools apply to the selection, or to the whole clip if nothing is selected.
- "Render edited pitch" re-runs only the voice model, so it is much faster than the first conversion.

Voice changer reads 16-bit PCM WAV. Long clips are processed in chunks, so there is no fixed length limit.

## Convert your RVC .pth to ONNX (on GitHub)
1. Get your `.pth` to the workflow. The GitHub website only uploads files under 25 MB, so either:
   - upload it to a GitHub Release or Hugging Face and paste the direct link into `model_url` when running the workflow, or
   - split it into parts under 25 MB (see `models/README.md`), or push it with git (limit 100 MB).
2. Actions -> **Convert RVC model to ONNX** -> Run workflow.
3. Download the `rvc-onnx-models` artifact. It contains:
   - `<name>.onnx` - your voice model (RVC v1 or v2 is auto-detected)
   - `<name>.json` - detected version and sample rate (type the sample rate into the app)
   - `vec-768-layer-12.onnx` (v2) or `vec-256-layer-9.onnx` (v1) - HuBERT/ContentVec
   - `rmvpe.onnx` - pitch model
4. Copy these to your phone and pick them in the app.
