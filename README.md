# Backpack Brawl AI

Android prototype for the 4x4 swipe-and-merge mini-game.

## Prototype features
- Android screen capture through MediaProjection.
- Accessibility service for user-authorized taps and directional swipes.
- Manual 16-point calibration in row-major order (left-to-right, top-to-bottom).
- Persistent calibration coordinates.
- Initial visual fingerprint pipeline that does not impose a fixed maximum rat level.
- Initial AI policy scaffold for collecting gameplay outcomes.

## Build APK
GitHub Actions builds a debug APK on pushes to `main` or manually:
**Actions → Android APK → Run workflow**.

Download the `BackpackBrawlAI-debug` artifact from the completed workflow.

## Current limitations
This is an experimental first build, not a finished trained AI. Reliable tile recognition, empty-cell detection, merge-event detection, reward calculation, and reinforcement learning still need implementation and testing against real gameplay. Automatic play should remain disabled until those parts are validated.
