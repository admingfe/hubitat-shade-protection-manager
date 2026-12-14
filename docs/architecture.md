# Architecture

One Groovy app, `apps/ShadeProtectionManager.groovy`. No driver.

## The idea

Direct sun fades fabric and wood and heats the room. The app keeps the patch of sunlight on the floor within an allowed depth from the window (default 1 ft), and lowers each shade only as far as that needs, so rooms stay light.

## The maths

1. **Where the sun is.** `sunPosition(lat, lon, ms)` uses the NOAA solar calculator equations and returns the azimuth (degrees clockwise from north) and altitude (degrees above the horizon, refraction included). The latitude and longitude come from the hub's own location setting every time; the app never stores them.
2. **Is the sun on the glass?** Only when it is above the horizon and less than 90 degrees either side of the direction the window faces.
3. **Profile angle.** The sun's height seen in a vertical slice straight out from the window: `tan(p) = tan(altitude) / cos(sun azimuth - facing)`. When the sun is off to the side, the profile angle is steeper than the altitude, so the light lands closer to the wall.
4. **How low the shade goes.** Light entering at height h lands h / tan(p) from the wall. To keep it within depth D, the shade's bottom edge must be at most `D * tan(p)` above the floor. With the glass from sill S to head H: `percent open = (D * tan(p) - S) / (H - S)`, clamped to 0..100 and rounded down to a step of 5.
5. **Overhang.** An eave sticking out P inches, with its edge G inches above the head, shades the glass down to `H + G - P * tan(p)`. If that is at or below the sill, the sun is not on the glass.

## What each shade does while the sun is on the glass

| Window has | Sheer | Blackout |
| --- | --- | --- |
| Sheer and blackout | Fully down (cuts glare and some UV, keeps the view) | Follows the maths |
| Blackout only | - | Follows the maths |
| Sheer only | Follows the maths | - |

**Hot days:** with a temperature sensor and threshold, the blackout's allowed depth becomes a percentage of normal (default 50%), so it drops further.
**Cloudy days:** with an outdoor light sensor, a reading below the threshold means no direct sun.

## Control loop (`tick`, every 15 minutes and after a hub restart)

For each shade of each window:

1. **Hand moves.** If the app positioned the shade, at least 3 minutes ago, and it is now more than 5% away from that, someone moved it. Since 0.5.1 the same goes for a shade the app does not own: `state.seen` keeps each shade's position from the last tick, and a change of more than 5% since then (not counting the first look, or a move the app sent less than 3 minutes ago) is a hand move. The app leaves it alone for the hold time (default 2 hours) and logs it. A night rule that closes everything counts too; its hold is over by the time the sun matters.
2. **Ownership.** The app owns a shade it positioned today that is still where it put it. It may raise or lower an owned shade. A shade it does not own it may only lower: it never opens a shade someone closed (a bedroom in the morning, for example).
3. **No sun on the glass.** It opens a shade only if it owns it, which means it lowered that shade today. Otherwise it leaves the shade alone. Nights are never touched.
4. **Small changes are skipped.** A move happens only when the change is at least the threshold (default 10%), or the target is fully open or fully closed.
5. **Preview.** Until a window's "Control automatically" is on, the app works everything out but moves nothing. The Windows and Plan pages show what it would do.

Positions inside the app are percent open (100 = open). Hubitat's `windowShade` standard is the same. Settings > Advanced flips this for drivers that report 100 as closed.

## House, floors and window sizes (0.2)

- **House direction** (Settings > House): the way the front wall faces. The four walls are front, +90, +180 and +270, each labelled like "W wall (255)". A window on a wall faces that way; "Exact degrees" is for angled or bay windows. Changing the house direction turns every wall-based window with it.
- **Floors** group windows and give the main page one drawing per floor. Each floor has a usual window size that new windows on it start with.
- **Window sizes** (sill and head heights) are shared: change one and every window using it follows. "Own measurements" is for a one-off window.
- **Shade roles** on the Shades page are guessed from the name: Sheer, Shear or Shr means sheer, anything else blackout. A taken role falls back to the other.
- **Rooms (0.5)** sit inside floors. A window in a room takes the room's floor. The main page has one section per room, with its own drawing, and labels drop the words the window's name shares with the room ("Kitchen West" in "Kitchen" reads "West"; a bare number reads "Window 3"). On upgrade, and after Quick setup step 3, windows without a room are grouped by name: trailing directions, numbers and "window" are dropped, and the rest is the room.
- **Migration from 0.1** runs once, on the first tick or page draw after deploy: each window goes on the first floor, on the wall matching its old direction (or Exact degrees), with its old sill and head as Own measurements.

## State and settings

- `state.windows`, `state.floors` and `state.sizes` hold the ids, in order. Details are ordinary settings, so the hub stores them with no Save button:
  - window `w<id>_`: name, floor, room, wall, facingDeg, size, sill, head, depth, ohDepth, ohGap, blackout, sheer, auto;
  - floor `f<id>_`: name, size;
  - room `r<id>_`: name, floor (0.5; `state.rooms` holds the ids);
  - size `z<id>_`: name, sill, head;
  - `houseFront`, `houseFrontDeg`.
- Which shades are in use is worked out from the window settings; nothing else records it.
- `state.own`: device id -> `[pos, t, day]`, where the app last put each shade.
- `state.hold`: device id -> time until which a hand-moved shade is left alone.
- `state.seen`: device id -> [pos, t, cmd]: the position at the last tick, or the one the app last sent (cmd).
- `state.log`: the last 100 moves.

## Pages

- **Quick setup** (link on the Windows page; a new install opens on it): 1 pick shades, 2 floors and each floor's usual size, 3 one window per unused shade (named after it, on the floor picked for it, shade in its guessed role), 4 the house direction plus each window's wall and size in one list.
- **Combining windows:** setup assumes one shade per window. Where a blackout and a sheer share a window, open either window and pick the other in "Combine with": its shade moves into the empty role and the other window is removed.
- **Windows (main), the overview (0.7):** one status line (active or paused by mode, time, sun, next opening, shades on hold), then per floor one row per room. Each window is a chip: its label, a small icon per shade with the closed part filled from the top (blackout dark, sheer light) read live from the device, an orange tick at the target, an orange border when the sun is on the glass, faded when preview only, and "held to <time>". Tapping a room opens **Room view**: the room's drawing (north up, labels on their walls, a dashed line toward the sun) and one card per window with its wall, size, shades and what it should do now.
- **Shades:** shades not on a window, each with a Put on window pick; shades on windows with their role.
- **Window, Floor, Size** editors; **Plan** (today, Jun 21, Sep 22 or Dec 21 as a grid: one row per window grouped by room, one column per hour with sun on some glass, overview icons in the cells, so more shades add rows, never columns); **Log**; **Settings** (shades, house, floors, sizes, protection, sensors).
