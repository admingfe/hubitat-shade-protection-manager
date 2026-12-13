---
name: reference_hub_devices_list_positions
description: Read every shade's live position and hub room in one call from /hub2/devicesList (data.currentStates, data.roomName, children); /device/fullJson has a different shape
metadata:
  type: reference
---

`GET /hub2/devicesList` (after the scripted login) returns `{devices: [{key, data, children, ...}]}`. Each `data` has `id`, `name`, `roomName`, `lastActivity` and `currentStates` as a list of `{key, value}` (position, level, windowShade, switch). Walk `children` too.

It is one call, and simpler than `/device/fullJson/<id>` per device, whose top level is not `device.currentStates` (indexing it that way returns null).

`roomName` is the hub's own Rooms feature. On the test hub most shades have it empty, so the app cannot rely on it for grouping.
