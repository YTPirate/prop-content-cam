# PropCam (Minimal Low-Size Dual-Cam Loop Recorder)

Built for Moto Edge 70 Fusion (Android 10–16):
- **HEVC (H.265) hardware encoding**: `720p @ 1.5 Mbps` (~180 MB / 15 min) or `1080p @ 2.5 Mbps` (~290 MB / 15 min).
- **Auto-chunk save**: Select **10 / 15 / 20 min** — auto-saves directly to `DCIM/PropCam` and starts the next clip.
- **Dual Camera PiP**: Uses Android `CameraManager.concurrentCameraIds` for video-call style Front+Back PiP, with automatic Single-Cam fallback if the OEM HAL blocks 3rd-party dual streaming.
- **DIM Mode + Foreground Service**: Tap `DIM` to darken the screen in a vehicle holder while recording continues.

## Cloud APK Build (Zero Android Studio Needed)
1. Create a new repo on GitHub (public or private).
2. Extract `PropCam-Android.zip` and upload/push all files (including `.github/workflows/build-apk.yml`) to the repo root.
3. Open the **Actions** tab -> click **Build PropCam APK** -> wait ~1–2 min -> download `PropCam-APK` artifact (`app-debug.apk`).
4. Transfer `app-debug.apk` to your phone and install (enable *Install unknown apps* when prompted).
