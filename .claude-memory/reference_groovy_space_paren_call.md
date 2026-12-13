---
name: reference_groovy_space_paren_call
description: In Groovy, `paragraph (a..b).collect { }` parses as `paragraph(a..b).collect { }`; build the value in a variable first
metadata:
  type: reference
---

`paragraph (0..<n).collect { int i -> ... }.join(" > ")` compiled fine, but Groovy treats `paragraph (0..<n)` as the method call and runs `.collect` on what it returns. On the test stub that failed with "No signature of method ... doCall() is applicable for argument types: (String)"; on the hub it would have drawn the raw range (2026-12-13, quick setup breadcrumb).

**How to apply:** in Hubitat page code, never start a command-style call's argument with a parenthesis and then chain on it. Put the value in a variable (`String crumbs = ...; paragraph crumbs`), or call with explicit parens around the whole argument: `paragraph((0..<n).collect { ... }.join(" > "))`.
