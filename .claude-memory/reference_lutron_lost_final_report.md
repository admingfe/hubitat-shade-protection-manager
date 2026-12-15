---
name: reference_lutron_lost_final_report
description: A Lutron shade can physically finish a move while the hub keeps windowShade "opening" and the old position for hours; refresh() fixes it
metadata:
  type: reference
---

Seen 2026-12-15: a morning rule opened three sheers at 9:30 AM. Two reported "set to 100%" 30 s later; the third logged only "is opening" and kept position 0 until 2:30 PM, though it was fully open. The app trusted the 0, so it never lowered that shade while the other two closed for the sun.

Since 0.7.5 the tick treats a shade whose `windowShade` is still `opening` or `closing` 3 minutes after it changed (from `currentState(attr).date`, else from the app's first sighting) as lost: it calls `refresh()`, forgets the last seen position (so the real one is not taken as a hand move), and runs again in 60 s. Verified live: refresh reported 100% at once and the next tick lowered it.

Check a shade's live state with `/hub2/devicesList` (see [[reference_hub_devices_list_positions]]); the hub log at `/logs/past/json` shows the device's "is opening" / "was set to" lines.
