# Sync across devices

Work on the tablet, check on the phone: every device has the same documents, without thinking about it.

> 🎬 Video: coming soon

![Sync across devices](../screenshots/19-settings-remote.png)

## What it does

- Documents live on your device. Connect a computer once and the app keeps a copy of your workspace there, in the background.
- Connect your phone (or another tablet) to the same computer and it receives the same documents, ink and chats. Do the heavy writing on the tablet; read, search and ask questions on the phone.
- Live sync follows changes within seconds; switch it off and tap Sync now if you prefer.
- If both sides changed a file, the newer one wins and the other is kept as "name (conflict).ext". Nothing is silently lost.
- Handwriting changed on two devices is merged page by page; a page changed on both is shown side by side until you pick one.
- Every transfer is checked end to end: a copy cut short or damaged on the way is never written, and sync never replaces a copy that changed while it was looking.
- **Earlier versions** (⋮ → Document): every copy of a document's handwriting that was kept when something replaced it, on this device and on the computer. Tap one to put it back; Undo brings back what it replaced.
- No Inkside account is needed: you paste an access token, and that is all. It works wherever the token's host can be reached: over the internet, the same Wi-Fi or Tailscale.
- Undo history stays on each device.

Set it up in [Connecting a computer](../connecting.md).

[← All features](README.md)
