# NursesPH Voice Over (Android)

A simple voice-over recorder for Android phones and tablets (Android 10 and up).

- Record, pause, resume, then **Stop & Save**. Each take is saved as one full `.m4a` file.
- Name the recording before saving. You can rename or delete it later.
- Files go to **Recordings › NursesPH Voice Over** (Android 12+) or **Music › NursesPH Voice Over** (Android 10–11).
- **Share** sends a recording to Google Drive, Messenger, Claude, or any other app.
- Recording keeps going when the screen is off or you switch apps.

## Building

Every push to the `voice-recorder-app` branch builds a signed APK on GitHub Actions.
The workflow commits the finished APK into `dist/`. If the build fails, it commits `dist/build-log.txt` instead.

The keystore in `app/` is only for signing personal test installs, so new builds install over old ones.
Use a separate private key before publishing on Google Play.
