---
name: reference_hubitat_sticky_header
description: position:sticky does nothing inside a Hubitat app page because the page card (.app-ui-container) has overflow:hidden; a <style> setting it to overflow:clip fixes it
metadata:
  type: reference
---

Seen on firmware 2.5.3.149 (2026-12-13). The page scrolls in a `div.overflow-y-scroll` below the hub's top bar, but the app's card in between, `div.mdl-card.app-ui-container`, has `overflow:hidden`. That makes the card the sticky element's scroll container, and the card never scrolls, so a sticky table header never sticks.

The fix, used on the Plan page: put `<style>.app-ui-container{overflow:clip}</style>` in the same paragraph as the table. `clip` clips like `hidden` but is not a scroll container, so the header sticks at `top:0` (just under the hub bar). The style lives only while that page is shown. Give sticky cells an opaque background: `var(--surface-a)` matches the hub's light and dark themes.
