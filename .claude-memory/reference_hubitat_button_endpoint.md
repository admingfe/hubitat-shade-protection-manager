---
name: reference_hubitat_button_endpoint
description: Press an app's button from a script with POST /installedapp/btn (id, name, settings[name]=clicked, name.type=button); it only calls appButtonHandler
metadata:
  type: reference
---

Read from the hub's own `/ui2/js/appUI.js` (firmware 2.5.3.149, 2026-12-13). A button click is:

`POST /installedapp/btn` with form fields `id=<installed app id>`, `name=<button name>`, `settings[<button name>]=clicked`, `<button name>.type=button`. The reply is `{"status":"success"}`.

It only calls the app's `appButtonHandler(name)`; no other setting is touched. That makes it the safe way to change the live app from a script (log in the way deploy.ps1 does). Used to switch on "Automatic for every window" (`btnAllAuto`) when the browser session had expired.

Do **not** script `/installedapp/update/json` the same way. The UI posts every input on the current page there, and a partial post may clear the inputs left out. If a change is needed, add an app button for it and press that.

Read the result back with `GET /installedapp/statusJson/<id>` (`appSettings`, `appState`). Parse it with a case-sensitive JSON parser: PowerShell's ConvertFrom-Json fails on its duplicate SYSTEM/system keys, so use `System.Web.Script.Serialization.JavaScriptSerializer`.
