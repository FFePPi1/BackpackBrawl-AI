# Backpack Brawl AI

Android prototype for the 4×4 swipe-and-merge mini-game.

## Implemented foundation
- MediaProjection capture; calibrated cell pixels are sampled directly on a background thread without allocating a full-screen bitmap on every frame.
- Accessibility service for calibrated directional swipes.
- Manual 16-point calibration in row-major order (left-to-right, top-to-bottom).
- 4×4 board model with simultaneous movement, one merge per tile per swipe, no hard-coded maximum rat level, and full-board move checks in all four directions.
- Merge destination tracking and tests for left, right, up and down.
- Visual cell features combine color histograms with coarse spatial shape; per-cell empty-slot baselines improve occupancy classification.
- Per-cell fingerprints detect changes in color and shape; stability checks count only newly captured frames.
- Conservative level matching rejects close/ambiguous matches. Online templates are capped at 12 samples per level.
- A guarded autoplay controller runs inside the foreground screen-capture service, not the Activity. It requires calibration, Accessibility and fresh capture; waits five seconds for switching into the game; checks stable frames; sends one swipe; waits for a changed board; validates the deterministic part of the predicted transition; and only then learns templates for newly merged levels.
- A persistent notification provides a stop action. Stopping screen capture also stops autoplay.
- A shallow two-ply move score. Random spawns are not guessed; the screen is re-read after each move.
- Verified turn, merge and training-sample counters are stored for diagnostics.

## Build APK
GitHub Actions → **Android APK** → **Run workflow**. Download the `BackpackBrawlAI-debug` artifact from the completed run.

## Important limitations
This is still an experimental prototype, not a validated hands-off bot. Visual occupancy and rat-level recognition have not yet been calibrated against real game screenshots. The first occupied rat seen during a fresh game is provisionally treated as level 0; new merge results are learned only when the observed board passes the transition checks. Actual swipe coordinates, animation timing, spawn behavior, game rules, and long-session stability still require real-device validation. If a cell or level is uncertain, the controller stops rather than guessing.

Do not treat a successful APK build as proof that the bot can already complete a game.
