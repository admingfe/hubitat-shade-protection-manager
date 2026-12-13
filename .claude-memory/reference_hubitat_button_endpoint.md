---
name: reference_hubitat_button_endpoint
description: Press an app's button with POST /installedapp/btn; set one setting with POST /installedapp/update/json using currentPage=logPage (a page with no inputs)
metadata:
  type: reference
---

Read from the hub's own `/ui2/js/appUI.js` (firmware 2.5.3.149, 2026-12-13). A button click is:

`POST /installedapp/btn` with form fields `id=<installed app id>`, `name=<button name>`, `settings[<button name>]=clicked`, `<button name>.type=button`. The reply is `{"status":"success"}`.

It only calls the app's `appButtonHandler(name)`; no other setting is touched. That makes it the safe way to change the live app from a script (log in the way deploy.ps1 does). Used to switch on "Automatic for every window" (`btnAllAuto`) when the browser session had expired.

To change a setting from a script, post one setting at a time to `/installedapp/update/json` with `id`, `formAction=update`, `currentPage=logPage` (a page with no inputs), `pageBreadcrumbs=[]`, `settings[<name>]=<value>` and `<name>.type=<decimal|number|enum|bool|text>`. Spiked on a throwaway instance on 2026-12-13: each post set only its setting and every other setting stayed. Never post with `currentPage` set to a page that has inputs: the UI posts every input on that page, and a partial post could clear the ones left out.

Read the result back with `GET /installedapp/statusJson/<id>` (`appSettings`, `appState`). Parse it with a case-sensitive JSON parser: PowerShell's ConvertFrom-Json fails on its duplicate SYSTEM/system keys, so use `System.Web.Script.Serialization.JavaScriptSerializer`.
