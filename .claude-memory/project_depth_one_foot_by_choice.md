---
name: project_depth_one_foot_by_choice
description: The live install's house-wide allowed sun depth is 1 ft on purpose (chosen 2026-12-14); do not "fix" it back to the 4 ft default
metadata:
  type: project
---

On 2026-12-14 the live install's `defaultDepth` was found at 1 ft, set from the Settings page after the 0.4.0 one-time 1 -> 4 switch. Asked whether to restore 4 ft, the owner chose to keep 1 ft.

**Why:** they prefer almost no direct sun on the floors, and accept that the sheers close fully on sunny afternoons.

**How to apply:** when a Plan cell looks "too closed", check the depth first and explain it rather than proposing 4 ft again. Per-window depth is the tool for exceptions. The code default stays 4 ft for new installs.
