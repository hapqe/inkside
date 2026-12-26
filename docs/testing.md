# Testing Inkside

Everything runs on the computer, without a device or an account. Each test starts its own host in
its own temporary folder; none touches the real workspace or the running bridge.

| What | Command | About |
|---|---|---|
| All host tests | `cd host && npm run test:all` | 20 s |
| All app tests and a short sync simulation | `app/build.sh`, then `app/tests/run_all.sh` | 1.5 min |
| Sync simulation | `app/tests/run_sync_sim.sh [seed]` | 1 min |
| Soak | `SECONDS_BUSY=300 DEVICES=4 app/tests/run_sync_sim.sh 77` | 6 min |

## The sync simulation

`app/tests/sim/SyncSim.java` runs the app's own sync classes for several devices against a real
host, on a clock 25 times as fast, through a proxy that delays, cuts, swallows answers and goes
dead. Meanwhile files are written and deleted, pages drawn on, chats continued, apps killed (the
device's folder is moved away under the old instance, so nothing it still does counts), the host
killed with SIGKILL, and the devices' clocks are off by up to a minute and a half. Then the network
gets well, and these must hold: all sides have the same files, nothing written is lost, no false or
repeated conflict copies, nothing moves any more, one push connection per device.

`CHAOS=none|light|heavy`, `DEVICES`, `SPEED`, `SIM_LOG=1`; `HOST_SRC` and `APP_SRC` run another
version's code (to see a test fail before a fix). A failed run keeps its folder and names it. The
seed fixes what people do, not the timing, so a failure may need a few runs to come back. **Run the
soak after any change to sync**: the rare losses only showed after some 100 app kills.

It is a simulation: Android's file system, memory limits, Doze, Wi-Fi and the screens are not in it.
Java's desktop `org.json` also orders keys differently from Android's.

## What to watch on the running system

- `GET /health` with the token: `activeChats`, `listeners`, `rssMb`.
- `host/logs/sync.log` (turned over at 10 MB, five kept): the same path sent again and again, 409s
  that do not end, `/sync/manifest` answers of hundreds of KB for a device that has the new app.
- `[io-watchdog]` in the bridge's log: the thread pool hung and the host restarted itself.

## Extensions with the screen off (on a rooted device)

Root can run an extension's action, or tap a place of a printout, exactly as a double tap with the pen
does, with no window and the phone asleep. The outcome is in logcat under `InksidePen`:

```sh
adb shell su -c "am broadcast -n 'me.hapke.inkside/.NeoPenMagic\$Wake' --es ext noise --es action start"
# both: the action as if that place had been read as it (pg, x, y and ext, action)
# with arguments: --es args '{\"minutes\":20}'; a place of a printout (mm): --es pg 3.27.551.10 --es x 66.7 --es y 203
```

Before it `dumpsys deviceidle force-idle` (Doze) and `kill` of the app's process make it the hard case; not
`am force-stop`, which cancels the extensions' alarms. Two things only show there: a service started
with no window gets no audio focus (Android 15), and root starting a service directly gets rights the
app does not have, so test through the broadcast.
