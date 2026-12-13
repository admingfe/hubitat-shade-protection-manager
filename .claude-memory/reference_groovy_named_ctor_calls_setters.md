---
name: reference_groovy_named_ctor_calls_setters
description: In a Groovy test fake, a field named `position` plus a `setPosition(p)` command means `new FakeShade(position: 0)` calls the command and records a phantom move
metadata:
  type: reference
---

Groovy's named-argument constructor sets each property through its setter. In `FakeShade`, the Hubitat command `setPosition(p)` was also the setter for the `position` field. So `new FakeShade(position: 0)` recorded a command nobody sent, and a test saw `[0, 100]` where it expected `[100]` (2026-12-12).

**How to apply:** in fakes for Hubitat devices, never name a field after an attribute whose command is `set<Attribute>` (position/setPosition, level/setLevel). Use `pos`, and have `currentValue("position")` return it.
