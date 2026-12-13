---
name: project_external_closes_starve_app
description: The app only raises shades it lowered, so when something else closes every shade overnight, the app does nothing all day
metadata:
  type: project
---

Seen live on 2026-12-13: every sheer was closed early in the morning by something other than this app (no app log entry). Through the afternoon the app moved nothing: its targets were all above the current (closed) positions, and the ownership rule forbids raising a shade it did not lower.

**Why:** ownership exists so the app never fights a person. The cost is that it cannot recover from a night routine or scene that closes everything.

**How to apply:** a fix (a morning open, or treating a scheduled close as reclaimable) is a product decision for the owner; open-before-sunset only covers the evening. See [[project_hub_shades_spike]].
