# Shade Protection Manager for Hubitat

A Hubitat app that keeps direct sun off your floors and furniture. Sun fades fabric and wood flooring and heats rooms, especially on west-facing glass in the afternoon. Closing the shades all day keeps the sun out, but it also makes the house dark. This app lowers each shade only as far as needed, and adjusts it as the sun moves.

## How it works

You set which way the front of the house faces, your floors, and a few named window sizes (for example "Floor-to-ceiling"). Then, for each window:

- which room (or floor) and wall it is on (its direction comes from the wall);
- which size it is;
- which shades it has (a blackout, a sheer, or both; the Shades page attaches them in one pick each);
- how far into the room sunlight may reach (for example 1 ft; 0 means no sun on the floor).

From your hub's location and the date and time, it works out where the sun is. It then works out how low each shade must be so that sunlight lands no further into the room than you allowed, and checks again every 15 minutes.

- **Sheer and blackout together:** while the sun is on the glass, the sheer goes fully down and the blackout lowers just enough.
- **Hot days (optional):** pick a temperature sensor, and on hot days the blackout drops further.
- **Cloudy days (optional):** pick an outdoor light sensor, and the shades stay up when there is no direct sun.
- **It follows the house mode:** in Settings > When, choose the modes it may move shades in (for example Home). In any other mode, such as Away, it moves nothing, including the before-sunset opening.
- **It respects people:** it never opens a shade someone closed. Any shade moved by hand (or by another rule) is left alone for 2 hours, whether or not the app moved it before. When the sun leaves the window it reopens only shades it lowered itself that day.
- **Preview first:** each window starts in preview, so you can check the plan before anything moves. The Plan page shows every window's positions hour by hour for today or the solstices and equinox.

## Requirements

- A Hubitat Elevation hub with its location set (Settings > Location and Mode).
- Shades whose driver has the Window Shade capability (`setPosition`). Tested with Lutron shades on Hubitat's built-in Lutron integration.

## Install

1. In Hubitat, open **Apps code**, click **New App**, then **Import**, and paste:
   `https://raw.githubusercontent.com/admingfe/hubitat-shade-protection-manager/main/apps/ShadeProtectionManager.groovy`
   Click **Import**, then **Save**.
2. Open **Apps**, click **Add User App**, and choose **Shade Protection Manager**.
3. In **Settings**, choose your shades and click **Done**.
4. Follow **Quick setup**: floors, one window per shade, then each window's wall and size. Combine a blackout window and a sheer window that are really one window from either window's page.
5. Check the **Plan** page, then turn on **Control automatically** one window at a time.

## Known limits

- It assumes a clear horizon: trees and neighbouring buildings are not modelled.
- It assumes shades that lower from the top (roller or roman shades). Bottom-up shades are not supported yet.
- This is a hobby project used in one home: MIT licence, no warranty.

## For developers

| Doc | For |
| --- | --- |
| [docs/architecture.md](docs/architecture.md) | The maths, the control rules and the state |
| [docs/development.md](docs/development.md) | Tests and deploy |
