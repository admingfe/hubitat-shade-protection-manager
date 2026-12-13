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

1. **Hand moves.** If the app positioned the shade, at least 3 minutes ago, and it is now more than 5% away from that, someone moved it. The app leaves it alone for the hold time (default 2 hours) and logs it.
2. **Ownership.** The app owns a shade it positioned today that is still where it put it. It may raise or lower an owned shade. A shade it does not own it may only lower: it never opens a shade someone closed (a bedroom in the morning, for example).
3. **No sun on the glass.** It opens a shade only if it owns it, which means it lowered that shade today. Otherwise it leaves the shade alone. Nights are never touched.
4. **Small changes are skipped.** A move happens only when the change is at least the threshold (default 10%), or the target is fully open or fully closed.
5. **Preview.** Until a window's "Control automatically" is on, the app works everything out but moves nothing. The Windows and Plan pages show what it would do.

Positions inside the app are percent open (100 = open). Hubitat's `windowShade` standard is the same. Settings > Advanced flips this for drivers that report 100 as closed.

## State

- `state.windows`: the window ids, in order. Each window's details are ordinary settings named `w<id>_...` (name, blackout, sheer, facing, facingDeg, sill, head, depth, ohDepth, ohGap, auto), so the hub stores them with no Save button.
- `state.own`: device id -> `[pos, t, day]`, where the app last put each shade.
- `state.hold`: device id -> time until which a hand-moved shade is left alone.
- `state.log`: the last 100 moves.

## Pages

Windows (main), Window (editor), Plan (hour by hour for today, Jun 21, Sep 22 or Dec 21), Log, Settings.
