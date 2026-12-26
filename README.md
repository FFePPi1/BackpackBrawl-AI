# Backpack Brawl AI

Android prototype for the 4×4 swipe-and-merge mini-game.

## Implemented foundation
- MediaProjection screen capture, with image analysis moved to a background thread.
- Accessibility service for calibrated directional swipes.
- Manual 16-point calibration in row-major order (left-to-right, top-to-bottom).
- 4×4 board model with simultaneous movement, one merge per tile per swipe, no hard-coded maximum rat level, and full-board move checks in all four directions.
- Merge destination tracking and tests for left, right, up and down.
- Visual cell features combining color histograms and coarse spatial shape.
- Per-cell fingerprints that change when the visual content changes; stability checks count only newly captured frames.
- Conservative level matching that rejects close/ambiguous matches.
- A guarded autoplay controller: it requires calibration, Accessibility and fresh screen capture; waits five seconds for switching into the game; checks stable frames; sends one swipe; waits for a changed board; validates the deterministic part of the predicted transition; and only then learns templates for newly merged levels.
- A shallow two-ply move score. Random spawns are not guessed; the screen is re-read after each move.

## Build APK
GitHub Actions → **Android APK** → **Run workflow**. Download the `BackpackBrawlAI-debug` artifact from the completed run.

## Important limitations
This is still an experimental prototype, not a validated hands-off bot. Visual occupancy and rat-level recognition have not yet been calibrated against real game screenshots. The first occupied rat seen during a fresh game is provisionally treated as level 0; new merge results are learned only when the observed board passes the transition checks. Actual swipe coordinates, animation timing, spawn behavior, game rules, and long-session stability still require real-device validation. If a cell or level is uncertain, the controller stops rather than guessing.

Do not treat a successful APK build as proof that the bot can already complete a game.
