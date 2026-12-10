# Zigbee Driver Exchange Utility for Hubitat

A Hubitat Elevation user app that batch-updates firmware on Inovelli Blue Series Zigbee switches and then refreshes each device's driver setup. For every selected device it does the following steps, one device at a time:

```
updateFirmware (on the current OEM driver)
  → wait until the switch reports a new firmware version (or a maximum wait expires)
  → change Type to the built-in "Device" driver → optional cleanup → Get Info → poll/verify
  → restore the original (or a specified) driver → initialize / configure(All) / refresh(All) / refresh
```

With the firmware step turned off, it is a general-purpose Zigbee driver exchange utility.

It is meant to replace a long manual process: clicking **Update Firmware**, waiting, swapping drivers, clicking **Get Info**, swapping back and clicking **Configure** and **Refresh**, repeated across dozens of switches.

> [!WARNING]
> **Unsupported and at your own risk.** The app calls Hubitat's *internal*, undocumented web endpoints (`/device/fullJson`, `/device/update`, `/device/runmethod`, `/device/edit`). A firmware update can change or break them without notice.
>
> - Take a hub backup before running a batch.
> - Test on one non-critical device first.
> - Firmware updates can't be undone from the app. Hubitat flashes whatever image it currently offers for the device.
>
> This project is not affiliated with or endorsed by Hubitat or Inovelli.

---

## Features

- **Operating profiles.** One selector loads preset options for Inovelli Blue Series firmware updates, other Zigbee firmware updates, or a driver exchange only.
- **Firmware first, on the OEM driver.** Sends `updateFirmware()` through the device's current driver. The Inovelli Blue Series drivers expose this command.
- **Detects completion.** The Inovelli driver re-reads the running firmware version (`fwVersion`/`fwDate`) only when `refresh()` runs. During the wait, the app sends a `refresh()` probe at a set interval and watches the version the switch reports. A changed version ends the wait early.
- **Target-version skipping.** Enter a target such as `3.07`. Devices already on it can skip the whole cycle, or only the firmware step.
- **Optional cleanup** on the temporary driver: delete scheduled jobs, child devices, current states and/or state variables. All off by default.
- **Verified Type changes.** After each driver change, the app reads back the device's `deviceTypeId` and checks it. Get Info and post-restore commands won't run unless the expected driver is confirmed.
- **Get Info verification modes**, from lenient to strict (see [Configuration](#configuration)).
- **Status page** with per-device cycle time, firmware update time, before/after firmware fields, commands run and warnings.
- **Recovers from stalls.** A watchdog resumes the queue if a scheduled step is lost. There's also a manual **Resume / Kick Stalled Queue** button.
- **Dry run.** Shows each device's current firmware and what would happen to it, without sending anything.

## Requirements

- Hubitat Elevation hub with the local web UI reachable at `127.0.0.1:8080` from apps (the default).
- Zigbee devices whose current driver exposes `updateFirmware`. Designed and tested with **Inovelli Blue Series VZM31-SN** (2-in-1 dimmer) on the Inovelli driver. Other Blue Series models whose Inovelli drivers share the same `fwVersion` / `refresh()` behavior should work, but test one first.
- Hubitat must have a firmware image available for the device. If none is newer, nothing is flashed and the device waits out the maximum wait (unless a target version lets it skip).
- If **Hub Security** is enabled, you'll need the hub username and password (entered in the app).

## Installation

1. **Apps Code → New App.** Paste `Zigbee_Driver_Exchange_Utility.groovy` and click **Save**.
2. **Apps → Add User App → Zigbee Driver Exchange Utility.**
3. Click **Done** once to finish installing, then reopen the app.
   > Hubitat doesn't reliably run scheduled handlers from an app that hasn't finished installing. The **Start** button stays hidden until installation is complete.

To upgrade, paste the new version over the existing app code and click **Save**. Saved settings carry over.

## Quick start

1. Choose an **Operating profile** (see below) and select **one** test device.
2. Leave **Dry run only** on and click **Start Dry Run**. Open the status page and check that the **Firmware** column shows `fwVersion=…`.
3. Enter the current firmware version in **Optional target firmware version(s)** (for example `3.07`).
4. Turn **Dry run only** off, type `EXCHANGE` in the confirmation box and click **START DRIVER EXCHANGE**.
5. When the test device completes cleanly, select the rest of the batch. Put switches closest to the hub first, so later updates can route through switches that are already updated.

## Operating profiles

Choosing a profile loads its preset options. You can change any option afterwards, and those edits are kept until you pick a different profile or click **Re-apply … preset**. Target firmware versions, devices, timing and Hub Security settings aren't touched by presets.

| Option | Inovelli Blue Series | Other Zigbee | Driver exchange only |
|---|---|---|---|
| Firmware update | On | On | Off |
| `refresh()` version probing | On, every 5 min | Off | — |
| Skip whole cycle at target | On | On | — |
| Cleanup deletions | Off | Off | Off |
| Get Info verification | `changed` | `accepted` | `accepted` |
| Post-restore commands | `initialize()` → `configure(All)` → `refresh(All)` | `configure()` → `refresh()` | `configure()` → `refresh()` |

**Custom** applies nothing and keeps every option as it is.

## How firmware detection works

| Source | Where it comes from | How the app uses it |
|---|---|---|
| `fwVersion`, `fwDate` | Inovelli driver state, written when the switch answers a Basic-cluster read (SW Build ID / date code) | **Trusted signal.** Reflects the firmware actually running. Refreshed by the app's `refresh()` probes. |
| `softwareBuild` | Hubitat Device Data | Fallback signal, used only when `fwVersion` isn't visible and only after a minimum wait. |
| `firmwareMT` | Hubitat Device Data from the switch's OTA query | **Display only.** The switch sends this with its *old* version when an update *starts*, so it can't signal completion. |

Per-device sequence:

1. `refresh()` probe, so the baseline version is current (not an old saved value).
2. Capture the baseline. If it matches a target version, skip (see the skip settings).
3. `updateFirmware()`.
4. Poll Device Data every *N* seconds and send a `refresh()` probe every *M* minutes.
5. When a new version appears, wait the post-update settle time (reboot/rejoin), then continue with the driver exchange.
6. If nothing changes before the maximum wait, record a warning and continue. Get Info will show the running firmware.

Detection is only as fast as the probe interval. With the default 5-minute probe, the reported "update took" time can be up to about 5 minutes longer than the actual flash.

## Configuration

### Firmware update

| Setting | Default | Notes |
|---|---|---|
| Run `updateFirmware()` before the driver exchange | On | Off = driver exchange only. |
| Maximum minutes to wait | 30 | 5–120. After this, the app warns and continues. |
| Probe the running version with `refresh()` | On | Without probing, the app usually can't detect completion and waits the full maximum. |
| Minutes between probes | 5 | 2–30. Lower = faster detection, more Zigbee traffic during the update. |
| Seconds between Device Data polls | 30 | 10–120. Reads the hub only; sends nothing to the switch. |
| Minimum minutes before a platform-only indicator is trusted | 3 | Applies only when `fwVersion` isn't visible. |
| Seconds to wait after a new version is detected | 90 | Lets the switch reboot and rejoin. |
| Optional target firmware version(s) | — | Comma-separated exact values, e.g. `3.07`. |
| Skip the whole cycle for devices already at a target version | On | Off = skip only `updateFirmware` and still run the exchange. |
| Continue if `updateFirmware()` is rejected | Off | Off = a rejected command fails the device. |

### Cleanup (optional, all off by default)

Runs on the temporary Device driver, before Get Info.

| Setting | Command | Notes |
|---|---|---|
| Delete scheduled jobs | `deleteAllScheduledJobs` | |
| Delete child devices | `deleteAllChildDevices` | **Dangerous.** Rules, dashboards and apps that use the child devices will break. |
| Delete current states / attributes | `deleteAllCurrentStates` | |
| Delete driver state variables | `deleteAllStates` | On Inovelli devices this also removes `fwVersion` until the post-restore `refresh()` reads it again. |

### Driver selection

| Setting | Default | Notes |
|---|---|---|
| Temporary driver name | `Device` | The built-in generic driver. |
| Restore target | Original | Or restore every device to one specific driver name. |
| deviceTypeId / readable type overrides | — | Only needed if automatic driver discovery fails. Turn on catalog logging to see candidates. |
| Internal update / command paths | `/device/update`, `/device/runmethod` | Advanced. |

### Get Info verification

| Mode | Passes when |
|---|---|
| `accepted` (default) | The command was accepted. Logs a warning if no Device Data change is visible. |
| `changed` | Device Data changed, **or** `softwareBuild` equals the switch-reported `fwVersion`. The second condition covers devices that were already current. |
| `inClusters` | In Clusters is present in Device Data. |

The strict modes (`changed`, `inClusters`) retry Get Info up to the configured number of attempts. If verification still fails, the device is marked **Failed** after its driver is restored.

### After restoring the driver

`initialize()`, `configure(All)`, `configure()`, `refresh(All)` and `refresh()` can each be turned on or off. They run in that order, spaced apart. `configure(All)` and `refresh(All)` are sent with typed ENUM arguments, as the Device Detail page does.

What each command does in the Inovelli Blue Series driver:

| Command | What it does |
|---|---|
| `initialize()` | Clears the driver's saved state (keeping group bindings), then runs `refresh()`. |
| `configure()` | Re-binds the switch's reporting to the hub, then runs `refresh()`. **Doesn't write any settings.** |
| `configure(All)` | Re-binds reporting, then writes **every** user-settable parameter to the switch: your saved Preferences value, or the driver default where none is saved. Overwrites settings changed at the switch itself. The heaviest command in the cycle. |
| `refresh()` | Read-only. Reads model, firmware version/date, key parameters, read-only parameters and the ones you've set. |
| `refresh(All)` | Read-only. Same as `refresh()`, but reads **every** parameter back. |

Recommended set for Inovelli: `initialize()` → `configure(All)` → `refresh(All)`. `refresh()` after `refresh(All)` adds nothing. To keep settings changed at the switch, use `configure()` instead of `configure(All)`.

#### Pick commands that match the driver

The `All` option belongs to the Inovelli drivers. On a driver whose `configure`/`refresh` take no option, `configure(All)` and `refresh(All)` fail. The app records those failures as post-restore warnings, not device failures, but the commands do nothing. Likewise, many drivers have no `initialize()`.

- **Inovelli Blue Series:** `initialize()`, `configure(All)` (or `configure()`), `refresh(All)`.
- **Other drivers:** check the device page's command list. Typically use `configure()` and `refresh()` only.

> [!CAUTION]
> The driver also offers `configure(Default)`, which erases saved Preferences and writes factory defaults to every parameter. The app never sends it.

### Timing and safety

| Setting | Default |
|---|---|
| Seconds after each driver save | 5 |
| Get Info settle / poll / max attempts | 15 s / 2 s / 2 |
| Seconds between post-restore commands | 5 |
| Final Device Data settle | 20 s |
| Seconds between devices | 20 (skipped devices: 5) |
| Watchdog recovery threshold | 90 s |
| Stop queue on first device failure | On |
| Dry run only | On |

For long overnight runs, consider turning **Stop queue on first device failure** off. A failed device is then flagged in the status table, and the rest of the batch keeps going.

## Firmware on non-Inovelli devices

The firmware step works on any Zigbee device whose current driver has an `updateFirmware` command, as long as Hubitat has a newer image for it. Caveats:

- **Usually no early completion.** Early detection relies on the Inovelli driver re-reading the running firmware into `fwVersion` when `refresh()` runs. Most other drivers don't store it, so the app falls back to Hubitat's `softwareBuild` Device Data. It's unclear whether the hub updates that field before a Get Info, so expect most non-Inovelli devices to wait the full maximum. Get Info then shows the firmware actually running.
- **Target skipping uses `softwareBuild`.** Enter the target exactly as the device page shows it under Device Data.
- **Set the maximum wait** to roughly how long one manual update takes on that device type.
- **Not for battery devices.** Sleepy sensors and remotes update very slowly and don't answer `refresh()` probes.
- **Not for Z-Wave.** Z-Wave firmware goes through Hubitat's separate Z-Wave firmware updater.

Run Inovelli switches and other devices as separate batches, using the matching profile for each.

## Status page

Each row shows:

- **Status.** Phase plus **Cycle** time (start to finish, failure or skip), or **Running** time for the current device.
- **Firmware.** Outcome (`Updated`, `Skipped (already at target)`, `No change detected`, …), **update took** time, and before/after firmware fields.
- **Get Info / Post-Restore.** Commands that ran successfully.
- **Message / Warnings.** Including any watchdog recoveries.

The header shows overall progress, total **Elapsed** time, the last progress step and the expected next step.

## Expected run time

Devices are processed one at a time on purpose. Overlapping Zigbee firmware updates slow the mesh down and can destabilize the coordinator.

Example timings from VZM31-SN switches updating from 3.04 to 3.07:

| Case | Cycle time |
|---|---|
| Already at target (skipped) | ~20 s |
| Updated | ~14 min (≈11 min of firmware wait at the default 5-min probe) |

The readiness panel shows the worst case (maximum wait plus exchange time per device). A 50-device batch that all need updating takes roughly 12 hours at default settings.

## Recovery

- **Watchdog.** Checks every 30 s. If a scheduled step is overdue, it resumes the expected step. If a command callback is overdue, it records a timeout so the queue can continue.
- **Resume / Kick Stalled Queue.** Manual version of the same recovery. It never re-sends a command that is still awaiting its callback.
- **Cancel Running Queue.** Stops the queue. If a device was mid-exchange, check its **Type** on the device page and set it back yourself if needed.

## Troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| Firmware column shows only `softwareBuild`, no `fwVersion` | The driver's state isn't visible in `/device/fullJson`, or the probe failed. Detection falls back to `softwareBuild`, which some users have seen show a new version when the switch didn't actually update. Check the hub logs. |
| Every device waits the full maximum | No newer image is available, or probing is off. Set a target version so already-current devices skip. |
| `updateFirmware was rejected` | The current driver has no `updateFirmware` command, or the hub refused it. The device stays on its original driver. |
| Post-restore warning on `configure(All)` / `refresh(All)` / `initialize()` | The driver doesn't support that command or option. Use `configure()` / `refresh()` (see [Pick commands that match the driver](#pick-commands-that-match-the-driver)). |
| Get Info verification failed on an already-current device | Fixed in v1.17. Use `accepted` mode, or update the app. |
| `Could not resolve temporary driver 'Device'` | Turn on catalog logging, find the Device driver's ID in the logs and enter it as the override. |
| Start button missing | Click **Done**, reopen the app. |

## Version history

| Version | Changes |
|---|---|
| 1.19 | Optional cleanup commands restored (all off by default, new setting names so old saved values are ignored). Operating profile selector with presets for Inovelli, other Zigbee and exchange-only runs. |
| 1.18 | Skip the whole cycle for devices already at the target version (optional). Per-device cycle time, firmware update time and total elapsed time on the status page. |
| 1.17 | Get Info `changed` verification accepts `softwareBuild` matching the switch-reported `fwVersion`, so devices already on current firmware no longer fail. |
| 1.16 | Firmware update phase with `refresh()` probing, early completion detection, target-version skipping and firmware info in dry run. Cleanup deletions removed (restored as options in 1.19). |
| 1.15 | Fast-callback race fix, queue watchdog, Resume button and per-command progress messages. |

## Disclaimer

Provided as-is, without warranty. You are responsible for backing up your hub and for any effect on your devices, automations and dashboards.
