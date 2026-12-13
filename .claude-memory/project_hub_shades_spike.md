---
name: project_hub_shades_spike
description: What the live hub's shades look like (2026-12-12) - Lutron "Lutron Shade" driver, position 100 = open, setPosition supported, app code id 406
metadata:
  type: project
---

Read-only spike on the live hub, 2026-12-12:

- The shades are 24 devices on Hubitat's built-in Lutron integration (driver "Lutron Shade", through two "Lutron Telnet" bridges).
- `position` and `level` match, and 100 = open, `windowShade` = open/closed/partially open. That is the Hubitat standard, so leave Settings > "100 as closed" off.
- Commands: `setPosition(0..100)`, `open`, `close`, `setLevel`, `startPositionChange`, `stopPositionChange`, `refresh`. The devices appear in `capability.windowShade` inputs.
- The bedroom windows have both blackout and sheer shades, paired one to one. Other rooms have a single shade per window.
- Sensors on the hub: several with `temperature` (indoor), and three indoor night lights with `illuminance`. There is no outdoor light sensor, so the cloudy-day option has nothing to use yet.
- Not yet observed: whether Lutron reports intermediate positions while a shade moves. The app's 3-minute settle time before deciding "moved by hand" covers either case.
- Hub: app code id 406. The live installed app is id 334. To remove an installed app: `GET /installedapp/forcedelete/<id>/quiet` (302 on success; the configure page then 404s). Used 2026-12-13 to remove a leftover unfinished copy.

Endpoints that work (after logging in): `GET /hub2/devicesList` (device tree; children nested under `children`; `currentStates` holds the attributes) and `GET /device/fullJson/<id>` (commands and capabilities). `/device/eventsJson/<id>` returned `[]`.
