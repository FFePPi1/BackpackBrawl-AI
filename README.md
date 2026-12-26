# Backpack Brawl AI

Android prototype for the 4×4 swipe-and-merge mini-game.

## Current implementation
- MediaProjection screen capture handled by a foreground service. Projection revocation stops autoplay and releases capture resources.
- Calibrated 16-point grid, entered row-by-row. Calibration order and approximate grid geometry are checked; numbered markers show the captured taps.
- Cell analysis reads only the calibrated pixels directly from the RGBA ImageReader buffer. It does not create a full-screen bitmap or copy the complete frame into a second pixel array. Each analyzed frame is published as one immutable snapshot so the controller cannot combine a board from one frame with a fingerprint from another.
- Cell features combine per-channel color histograms and a coarse spatial luminance map. Per-cell empty-slot baselines are learned after repeated stable observations.
- Rat levels are matched against multiple visual templates. New merged levels are learned from the predicted merge destination only after the resulting board is stable and passes transition checks. Templates are capped at 12 samples per level.
- The board model supports simultaneous movement, one merge per tile per swipe, arbitrary non-negative levels within the integer representation, and all four directions even when all 16 cells are occupied.
- Merge destination tracking has regression tests for all four directions, multiple rows/columns, separated equal tiles, and 500 seeded random boards.
- The move planner uses merge opportunity, free space, adjacency, smoothness, monotonic layout and high-level corner preservation. It does not invent random spawn positions; the board is captured again after each swipe.
- The app includes a picker for installed launchable apps. Autoplay requires an explicit selected game package and sends swipes only while that exact package is foreground; other apps are ignored. This prevents accidental swipes in unrelated apps.
- Autoplay runs inside the screen-capture service, checks fresh and stable snapshots, and requires a minimum confidence for level matches. Post-swipe verification requires every modelled tile to remain in its predicted cell and level, permits at most one extra occupied cell as a random spawn, and permits an unknown level only at a predicted merge destination. Any other discrepancy stops autoplay before training. Diagnostics show attempted/verified turns, merges and newly learned samples. A persistent notification provides a stop action.

## Build APK
GitHub Actions → **Android APK** → **Run workflow**. Download the `BackpackBrawlAI-debug` artifact from the completed run.

## Limitations
This remains an experimental prototype. Recognition thresholds, rat-level appearance matching, swipe coordinates and game-specific spawn behavior still need validation against real game screenshots on the target phone. The successful Android build and unit tests do not prove that the bot can already complete a game unattended. If any cell or level is uncertain, autoplay stops rather than taking an unverified action.
