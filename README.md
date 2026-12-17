# Logo Remover (Android)

Picks every .mp4 inside a main folder and its subfolders, one by one, finds a moving/blinking logo,
blends it into the background, saves `<name>_clean.mp4` in the SAME subfolder, then deletes the original.

    main/
      jason/
        video1.mp4  ->  video1_clean.mp4 (video1.mp4 deleted)

## Using the app
1. Select main folder (grant access).
2. Built-in logos: put your logo images (png/jpg/webp) in `app/src/main/assets/logos/` in the repo
   before building. The app loads ALL of them automatically - nothing to pick while it runs.
   The "Add an extra logo image" button is optional and adds one more on top of the built-in ones.
   To make a logo image: take a CLEAN screenshot of a frame where the logo is visible (no red circles
   or drawings!) and crop tightly around the logo text only. Any screenshot size is fine.
   Optional: type the logo text (e.g. Tik.Porn). If the image match fails on a frame, the app reads
   the left/right edges with on-phone text recognition and looks for that text. This is slower.
   "Mask before/after (ms)": how long before the logo first appears and after it disappears the area
   stays masked. Minimum before = about 350 ms (the video is checked 3 times per second).
3. Strictness: lower = finds more (may false-detect), higher = stricter. Start at 45%.
   After each video the log shows "best match X%". If it is below the strictness, lower the slider
   a little under that number.
4. Tap "Allow background running (battery)" once, then Start.
   It runs as a background service with a notification (Stop button inside), so you can lock the
   screen or leave the app. Keep the phone charging for long jobs.
   "Fast encoding" uses the phone's hardware video encoder; untick it for best quality per file size.

Videos where no logo is found are left untouched.

## Build
Upload this zip to a GitHub repo together with the workflow file (.github/workflows/build.yml).
The workflow unzips it, builds the APK and uploads it under Actions > latest run > Artifacts.
