/**
 *  Zigbee Driver Exchange Utility
 *
 *  Version: 1.20
 *  Date: 2026-12-10
 *
 *  Purpose:
 *  - One-time maintenance utility to automate the manual Hubitat workflow (tuned for Inovelli Blue Series):
 *
 *      Update Firmware (on current OEM driver) -> wait up to N min or until the switch reports a new version
 *        -> Device -> Get Info -> poll/verify -> OEM/selected driver -> initialize/configure/refresh
 *
 *  v1.20:
 *  - Live status updates (Hubitat 2.3.7.114+). The status blocks on the main and status pages are tagged
 *    for Hubitat's server-side live update (ssr-location-state-<event>). The app sends a location event
 *    when a device starts, finishes, fails or is skipped (or on every step, if selected), and Hubitat
 *    calls processServerSideRender() to swap in a fresh status block without reloading the page.
 *
 *  v1.19:
 *  - Restores the optional cleanup commands on the temporary Device driver (delete scheduled jobs,
 *    child devices, current states, state variables). All default to OFF. They use new setting names,
 *    so values saved by v1.15 and earlier are not picked up again.
 *  - Adds an Operating profile selector that loads preset options:
 *      Inovelli Blue Series firmware update + exchange, Other Zigbee firmware update + exchange,
 *      Driver exchange only (generic commands), or Custom (no preset). Options can still be changed
 *      after a preset is loaded; a button re-applies the preset.
 *
 *  v1.18:
 *  - New option (default on): a device whose switch-reported firmware already matches a target version
 *    skips the whole cycle (no driver exchange, Get Info, or initialize/configure/refresh). Only the
 *    read-only pre-update refresh() probe is sent, so the version check is current.
 *  - Adds per-device cycle time (start to finish/fail/skip) and firmware update time to the status table,
 *    plus total queue elapsed time.
 *
 *  v1.17:
 *  - Fixes Get Info "changed" verification failing on devices whose firmware was already current
 *    (Get Info re-reports identical Device Data, so nothing "changes"). The "changed" mode now also
 *    passes when Hubitat's softwareBuild Device Data equals the version the switch itself reported
 *    (driver fwVersion), i.e. Get Info data agrees with the running firmware.
 *
 *  v1.16:
 *  - Adds a firmware phase that runs first, on the device's current (OEM) driver:
 *      1. optional pre-update refresh() probe so the driver re-reads the running version (fwVersion/fwDate),
 *      2. firmware baseline capture from /device/fullJson (optionally skip devices already at a target version),
 *      3. updateFirmware(),
 *      4. wait up to the configured maximum (default 30 min). Every poll reads fresh fullJson; every probe
 *         interval the app sends refresh() so the Inovelli driver re-reads Basic-cluster SW Build ID (state.fwVersion).
 *         A changed device-reported version (or a match with the target version) ends the wait early,
 *      5. a post-update settle period for the reboot/rejoin, then the normal driver exchange.
 *  - Removes the deletion commands (scheduled jobs / child devices / current states / state variables).
 *    The temporary Device-driver step now runs Get Info only.
 *  - Re-captures Device Data immediately before the Device-driver swap so Get Info "changed" verification
 *    is not satisfied by the firmware update itself.
 *  - Dry run now also reports each device's current firmware fields and whether it would be skipped.
 *
 *  v1.15:
 *  - Fixes a fast-callback race exposed by longer batches. The pending asynchronous command is now
 *    stored in atomicState before /device/runmethod is submitted, so a callback cannot arrive before
 *    the queue can see its token. A narrowly validated early-callback recovery path is also retained.
 *  - Adds a queue watchdog. If a scheduled continuation is lost, the watchdog resumes the exact
 *    expected handler; if no handler was recorded, it infers the safest continuation from the
 *    frozen queue phase and command index.
 *  - Adds a Resume / Kick Stalled Queue button for manual recovery without cancelling the batch.
 *  - Adds accurate per-device progress messages for each cleanup and post-restore command.
 *  - Retains the confirmed JSON command format, including typed ENUM arguments for configure(All)
 *    and refresh(All), and the execution order initialize(), configure(All), configure(),
 *    refresh(All), refresh().
 *
 *  IMPORTANT:
 *  - This app uses unsupported Hubitat internal web endpoints. Test on one non-critical
 *    device first. Take a hub backup before running on a large batch.
 *  - The app uses unsupported Hubitat internal JSON/form endpoints. It reads
 *    /device/fullJson/[id], resolves driver IDs, posts /device/update, verifies the saved Type,
 *    and invokes commands through /device/runmethod.
 *  - Deleting child devices can break dashboards/apps/rules that reference those child devices.
 *
 *  Installation:
 *  - Apps Code -> New App -> paste this file -> Save.
 *  - Apps -> Add User App -> "Zigbee Driver Exchange Utility".
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

definition(
    name: "Zigbee Driver Exchange Utility",
    namespace: "JohnFLand",
    author: "John Land",
    description: "Update Zigbee (Inovelli Blue Series) firmware, wait for the new version, then exchange drivers through the built-in Device driver, run Get Info, restore and initialize the selected driver.",
    category: "Utility",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: "",
    importUrl: "https://raw.githubusercontent.com/JohnFLand/Inovelli-Blue-FW-updater-for-Hubitat/refs/heads/main/Zigbee_Driver_Exchange_Utility.groovy"
)

preferences {
    page(name: "mainPage")
    page(name: "statusPage")
}

def mainPage() {
    dynamicPage(name: "mainPage", title: "Zigbee Driver Exchange Utility", install: true, uninstall: true) {
        section("Read This First") {
            paragraph """
                <div style='border:1px solid #b00020;background:#fff5f5;border-radius:6px;padding:10px;'>
                    <b>Danger / unsupported:</b> This app automates the manual Device Type exchange by posting to Hubitat internal pages.
                    Test on 1 device first. Take a hub backup before running this on ~50 devices.
                    Firmware updates cannot be undone from here, and Hubitat flashes whatever image it currently offers for the device.
                    Devices run strictly one at a time; a batch of ~50 can take many hours.
                </div>
            """
        }

        section("Operating Profile") {
            input "appProfile", "enum",
                title: "Operating profile",
                description: "Selecting a profile loads its preset options below. You can still change any option afterwards.",
                options: profileOptions(),
                required: false,
                submitOnChange: true
            def applied = applyProfileIfChanged()
            if (applied) paragraph "<span style='color:#2e7d32;'>Loaded the <b>${htmlEscape(profileOptions()[applied] ?: applied)}</b> preset.</span>"
            def profileHelp = profileDescription(appProfile?.toString())
            if (profileHelp) paragraph profileHelp
            if (appProfile && appProfile != "custom") {
                input "applyProfileBtn", "button", title: "Re-apply ${profileOptions()[appProfile] ?: appProfile} preset"
            }
        }

        section("Devices") {
            input "selectedDevices", "capability.*",
                title: "Select devices to exchange",
                description: "Start with one test device. Selection changes are saved immediately; verify the exact queue shown below before Start.",
                multiple: true,
                required: true,
                submitOnChange: true
        }

        section("Driver Selection") {
            paragraph """
                <div style='border:1px solid #ddd;background:#fafafa;border-radius:6px;padding:8px;'>
                    This app uses Hubitat's internal <code>/device/update</code> endpoint for Type changes and verifies each change with <code>/device/fullJson/[id]</code>
                    before Get Info or post-restore commands are allowed to run. Every device command uses the confirmed asynchronous JSON route:
                    <code>POST http://127.0.0.1:8080/device/runmethod</code> with <code>Content-Type: application/json</code>
                    and a body containing <code>id</code>, <code>method</code>, and <code>args</code>.
                </div>
            """

            input "genericDeviceDriverName", "string",
                title: "Temporary driver name",
                description: "Usually exactly: Device",
                defaultValue: "Device",
                required: true

            input "genericDeviceTypeIdOverride", "string",
                title: "Optional temporary driver deviceTypeId override",
                description: "Leave blank unless the app cannot discover the built-in Device driver ID. The status/logs will show catalog matches when debug is enabled.",
                required: false

            input "genericDeviceTypeReadableTypeOverride", "enum",
                title: "Optional temporary driver readable type override",
                description: "Leave Auto unless the hub rejects the update. Built-in drivers normally use System; custom drivers normally use User.",
                options: ["": "Auto", "System": "System / built-in", "User": "User / custom"],
                defaultValue: "",
                required: false

            input "restoreMode", "enum",
                title: "Restore target after Get Info",
                options: [
                    "original": "Restore each device to the original Type detected at start",
                    "specific": "Restore every device to the specific Type name below"
                ],
                defaultValue: "original",
                required: true,
                submitOnChange: true

            if ((restoreMode ?: "original") == "specific") {
                input "targetDriverName", "string",
                    title: "Specific target driver Type name",
                    description: "Must match the driver display name. If the app cannot discover it, use the optional deviceTypeId override below.",
                    required: true

                input "targetDeviceTypeIdOverride", "string",
                    title: "Optional target driver deviceTypeId override",
                    description: "Leave blank unless the app cannot discover the target driver ID.",
                    required: false

                input "targetDeviceTypeReadableTypeOverride", "enum",
                    title: "Optional target driver readable type override",
                    description: "Leave Auto unless the hub rejects the update. Custom/user drivers normally use User.",
                    options: ["": "Auto", "System": "System / built-in", "User": "User / custom"],
                    defaultValue: "",
                    required: false
            }

            input "deviceUpdatePath", "string",
                title: "Internal device update path",
                description: "Advanced. Default /device/update.",
                defaultValue: "/device/update",
                required: true

            input "deviceCommandPath", "string",
                title: "Internal device command path",
                description: "Advanced. Default /device/runmethod.",
                defaultValue: "/device/runmethod",
                required: true

            input "logDriverCatalogDebug", "bool",
                title: "Log driver catalog/discovery details",
                description: "Enable if the app cannot resolve Device or your target driver name.",
                defaultValue: false
        }

        section("Firmware Update (runs first, on the device's current OEM driver)") {
            input "runFirmwareUpdateOpt", "bool",
                title: "Run updateFirmware() before the driver exchange",
                description: "Requires the current driver to expose an updateFirmware command (the Inovelli Blue Series drivers do).",
                defaultValue: true,
                submitOnChange: true

            if (runFirmwareUpdateOpt != false) {
                input "firmwareMaxWaitMinutes", "number",
                    title: "Maximum minutes to wait for the firmware update",
                    description: "Default 30. If no new version is detected by then, the app records a warning and continues with the driver exchange.",
                    defaultValue: 30,
                    range: "5..120"

                input "firmwareProbeOpt", "bool",
                    title: "Probe the running version with refresh() during the wait",
                    description: "Recommended. The Inovelli driver only re-reads fwVersion when refresh() runs, so without probing the app usually cannot detect completion and waits the full maximum.",
                    defaultValue: true,
                    submitOnChange: true

                if (firmwareProbeOpt != false) {
                    input "firmwareProbeIntervalMinutes", "number",
                        title: "Minutes between refresh() version probes",
                        description: "Default 5. The first probe runs this many minutes after updateFirmware is accepted.",
                        defaultValue: 5,
                        range: "2..30"
                }

                input "firmwarePollSeconds", "number",
                    title: "Seconds between firmware Device Data polls",
                    description: "Default 30. Polls read /device/fullJson only; they send nothing to the switch.",
                    defaultValue: 30,
                    range: "10..120"

                input "firmwareMinWaitMinutes", "number",
                    title: "Minimum minutes before a platform-only indicator is trusted",
                    description: "Default 3. Applies only when the driver's own fwVersion is not visible and the app has to rely on Hubitat's softwareBuild Device Data.",
                    defaultValue: 3,
                    range: "1..30"

                input "firmwarePostUpdateSettleSeconds", "number",
                    title: "Seconds to wait after a new version is detected",
                    description: "Default 90. Lets the switch finish rebooting/rejoining before the Type change.",
                    defaultValue: 90,
                    range: "15..600"

                input "firmwareTargetVersions", "string",
                    title: "Optional target firmware version(s)",
                    description: "Comma-separated exact values, e.g. 3.04 or 3.04, 01020304. Devices already reporting a listed value skip the update and wait; a device that reaches a listed value ends its wait early.",
                    required: false

                input "skipWholeCycleAtTarget", "bool",
                    title: "Skip the whole cycle for devices already at a target version",
                    description: "On = no driver exchange, Get Info, or initialize/configure/refresh for those devices. Off = skip only updateFirmware and still run the exchange. Has no effect unless a target version is entered.",
                    defaultValue: true

                input "continueIfFirmwareCommandFails", "bool",
                    title: "Continue the driver exchange if updateFirmware() is rejected",
                    description: "Off = treat a rejected updateFirmware command as a device failure.",
                    defaultValue: false
            }
        }

        section("Cleanup and Get Info While Temporarily Using Device Driver") {
            paragraph "Optional cleanup commands run first (all off by default), then Get Info runs as the final temporary Device-driver command. The app polls fresh Device Data and may fetch Device Detail HTML as a supplemental verification source; that server-side fetch does not run browser JavaScript."

            input "cleanupScheduledJobsOpt", "bool",
                title: "Delete scheduled jobs",
                defaultValue: false

            input "cleanupChildDevicesOpt", "bool",
                title: "Delete child devices",
                description: "Dangerous: rules, dashboards and apps that use those child devices will break. Leave off unless you are sure.",
                defaultValue: false

            input "cleanupCurrentStatesOpt", "bool",
                title: "Delete current states / attributes",
                defaultValue: false

            input "cleanupStateVariablesOpt", "bool",
                title: "Delete driver state variables",
                defaultValue: false

            input "getInfoVerificationMode", "enum",
                title: "Get Info verification",
                description: "The generic mode does not assume every Zigbee device reports the same fingerprint fields. Strict modes are available for testing.",
                options: [
                    "accepted": "Command accepted; warn if no visible Device Data change (recommended for mixed devices)",
                    "changed": "Require a Device Data change, or softwareBuild matching the switch-reported fwVersion",
                    "inClusters": "Require In Clusters to be present"
                ],
                defaultValue: "accepted",
                required: true
        }

        section("After Restoring Target Driver") {
            paragraph "Bracketed notes describe the Inovelli Blue Series driver. Other drivers may behave differently, and may not support initialize() or the All option."

            input "runInitializeOpt", "bool",
                title: "Run initialize() [clears driver state, then runs refresh()]",
                defaultValue: true

            input "runConfigureOpt", "bool",
                title: "Run configure(All) [re-binds reporting; writes all parameter values]",
                description: "Passes the ENUM value All to drivers that expose the extended configure command. Normally select this or configure(), not both.",
                defaultValue: true

            input "runConfigureNoArgOpt", "bool",
                title: "Run configure() [re-binds reporting; writes no parameters]",
                description: "For standard drivers whose Configure command has no parameter. Normally select this or configure(All), not both.",
                defaultValue: false

            input "runRefreshAllOpt", "bool",
                title: "Run refresh(All) [reads all parameter values]",
                description: "Passes the ENUM value All to the driver's refresh command.",
                defaultValue: true

            input "runRefreshOpt", "bool",
                title: "Run refresh() [reads key and user-set parameters]",
                description: "Runs separately even when refresh(All) is also selected.",
                defaultValue: true
        }

        section("Timing") {
            input "saveSettleSeconds", "number",
                title: "Seconds to wait after each driver save",
                description: "Default 5 seconds. Increase if Hubitat is slow to show the new command list after Type changes.",
                defaultValue: 5,
                range: "2..120"

            input "getInfoSettleSeconds", "number",
                title: "Seconds to keep the Device driver active after each Get Info attempt",
                description: "Default 15 seconds. The app polls fresh Device Data while the temporary Device driver remains active.",
                defaultValue: 15,
                range: "3..120"

            input "getInfoPollSeconds", "number",
                title: "Seconds between Get Info verification polls",
                description: "Default 2 seconds. Each poll bypasses the fullJson cache.",
                defaultValue: 2,
                range: "1..15"

            input "getInfoMaxAttempts", "number",
                title: "Maximum Get Info attempts",
                description: "Default 2. Applies only to strict verification modes.",
                defaultValue: 2,
                range: "1..5"

            input "postCommandSpacingSeconds", "number",
                title: "Seconds between post-restore commands",
                description: "Default 5 seconds to avoid flooding the Zigbee device with configure/refresh traffic.",
                defaultValue: 5,
                range: "1..60"

            input "deviceDataSettleSeconds", "number",
                title: "Seconds to wait after the final device command",
                description: "Default 20 seconds to allow Zigbee replies and Device Data updates before advancing.",
                defaultValue: 20,
                range: "5..180"

            input "betweenDeviceSeconds", "number",
                title: "Seconds to wait between devices",
                description: "Default 20 seconds. Increase to be gentle on the Zigbee mesh.",
                defaultValue: 20,
                range: "5..600"

            input "watchdogStallSeconds", "number",
                title: "Seconds before the queue watchdog attempts recovery",
                description: "Default 90 seconds. The watchdog never interrupts an active command before its normal 60-second callback timeout; it only recovers a lost continuation or an overdue callback.",
                defaultValue: 90,
                range: "60..600"

            input "stopOnFirstFailure", "bool",
                title: "Stop queue on first device failure",
                defaultValue: true
        }

        section("Hub Security") {
            paragraph "Only needed if Hub Security/login is enabled for the Hubitat web UI."
            input "hubSecurityEnabled", "bool",
                title: "Hub Security enabled",
                defaultValue: false,
                submitOnChange: true

            if (hubSecurityEnabled) {
                input "hubSecurityUser", "text",
                    title: "Hub Security username",
                    required: true

                input "hubSecurityPassword", "password",
                    title: "Hub Security password",
                    required: true
            }
        }

        section("Safety") {
            input "dryRun", "bool",
                title: "Dry run only",
                description: "Recommended first pass. It builds the queue and detects/restores driver names, but does not post changes.",
                defaultValue: true,
                submitOnChange: true

            if (dryRun == false) {
                input "confirmPhrase", "string",
                    title: "Type EXCHANGE to enable the Start button",
                    description: "This prevents accidental runs.",
                    required: true
            }

            input "enableDebugLogging", "bool",
                title: "Enable debug logging",
                defaultValue: false
        }

        section("Live Status") {
            input "liveStatusMode", "enum",
                title: "Live status updates",
                description: "Needs Hubitat 2.3.7.114 or newer. Each update is a location event named ${liveStatusEventName()}, visible in the Location event log.",
                options: [
                    "device": "When each device starts, finishes, fails or is skipped (about 2 events per device)",
                    "step": "On every step, including firmware-wait polls (live timers; many more events)",
                    "off": "Off (use Refresh Status Page)"
                ],
                defaultValue: "device",
                required: false
        }

        section("Run") {
            if (state.driverExchange?.running) {
                paragraph liveStatusHtml(true)
                input "resumeBtn", "button", title: "Resume / Kick Stalled Queue"
                input "cancelBtn", "button", title: "Cancel Running Queue"
            } else if (state.appInstalled != true) {
                paragraph """
                    <div style='border:1px solid #b00020;background:#fff5f5;border-radius:6px;padding:10px;'>
                        <b>App installation is not complete.</b><br>
                        Click <b>Done</b> at the bottom of this page, then reopen the app. Hubitat does not reliably execute
                        scheduled <code>runIn()</code> handlers from an app's initial, not-yet-installed preferences page.
                    </div>
                """
                if (state.driverExchange) {
                    input "clearBtn", "button", title: "Clear Saved Status"
                }
            } else {
                paragraph renderReadinessHtml()
                input "startBtn", "button", title: dryRun ? "Start Dry Run" : "START DRIVER EXCHANGE"
                if (state.driverExchange) {
                    input "clearBtn", "button", title: "Clear Saved Status"
                }
            }

            href name: "openStatus",
                title: "Open Status Page",
                description: "View detailed queue status.",
                page: "statusPage"
        }
    }
}

def statusPage() {
    dynamicPage(name: "statusPage", title: "Zigbee Driver Exchange Status", install: false, uninstall: false) {
        section("Status") {
            paragraph liveStatusHtml(false)
        }

        section("Actions") {
            href name: "refreshStatus",
                title: "Refresh Status Page",
                description: "Reload status.",
                page: "statusPage"

            if (state.driverExchange?.running) {
                input "resumeBtn", "button", title: "Resume / Kick Stalled Queue"
                input "cancelBtn", "button", title: "Cancel Running Queue"
            } else if (state.driverExchange) {
                input "clearBtn", "button", title: "Clear Saved Status"
            }

            href name: "backMain",
                title: "Back to Main Page",
                description: "Return to settings.",
                page: "mainPage"
        }
    }
}

def installed() {
    state.appInstalled = true
    log.info "Installed ${app.name}"
    initialize()
}

def updated() {
    state.appInstalled = true
    log.info "Updated ${app.name}"
    // v1.19: legacy cleanup settings (default ON in v1.15) are replaced by new, default-OFF settings.
    ["deleteScheduledJobsOpt", "deleteChildDevicesOpt", "deleteCurrentStatesOpt", "deleteStateVariablesOpt"].each {
        if (settings?.containsKey(it)) app.removeSetting(it)
    }
    initialize()
}

def initialize() {
    // No subscriptions are needed. If the app code was updated while a queue was running,
    // re-arm the independent watchdog so the frozen queue can still recover.
    if (state.driverExchange?.running) scheduleDriverExchangeWatchdog()
}

def appButtonHandler(btn) {
    switch (btn) {
        case "startBtn":
            startDriverExchangeQueue()
            break
        case "cancelBtn":
            cancelDriverExchangeQueue()
            break
        case "resumeBtn":
            resumeDriverExchangeQueue("manual button")
            break
        case "clearBtn":
            clearDriverExchangeStatus()
            break
        case "applyProfileBtn":
            if (appProfile && appProfile != "custom") applyProfilePreset(appProfile.toString())
            break
        default:
            log.warn "Unknown button: ${btn}"
    }
}

// -----------------------------------------------------------------------------
// Queue scheduling, pending-command state, and recovery
// -----------------------------------------------------------------------------

def currentPendingDeviceCommand() {
    try {
        def p = atomicState.driverExchangePendingCommand
        return p instanceof Map ? (p as Map) : null
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Could not read atomic pending command: ${e.message}"
        return null
    }
}

def storePendingDeviceCommand(Map pending) {
    atomicState.driverExchangePendingCommand = pending ?: null
}

def clearPendingDeviceCommand(String token = null) {
    try {
        def current = currentPendingDeviceCommand()
        if (token == null || current?.token?.toString() == token.toString()) {
            atomicState.driverExchangePendingCommand = null
        }
    } catch (Exception e) {
        log.warn "Could not clear atomic pending command: ${e.message}"
    }
}

def scheduleDriverExchangeWatchdog() {
    unschedule("driverExchangeWatchdog")
    if (state.driverExchange?.running) runIn(30, "driverExchangeWatchdog")
}

def markExchangeProgress(Map q, String description = null) {
    q = q ?: (state.driverExchange ?: [:])
    q.lastProgressAt = now()
    q.lastProgressAtText = nowFormatted()
    if (description) q.lastProgress = description
    return q
}

def scheduleExchangeStep(Map q, int delaySeconds, String handler, String description = null) {
    q = q ?: (state.driverExchange ?: [:])
    int delay = Math.max(1, delaySeconds)
    q.expectedHandler = handler
    q.expectedDueAtMs = now() + (delay * 1000L)
    q.expectedDescription = description ?: handler
    q = markExchangeProgress(q, "Scheduled ${q.expectedDescription}")
    state.driverExchange = q
    runIn(delay, handler)
    scheduleDriverExchangeWatchdog()
    publishLiveStatus(q.expectedDescription?.toString() ?: handler, true)
}

def beginExchangeHandler(String handler) {
    def q = state.driverExchange ?: [:]
    if (q.expectedHandler?.toString() == handler) {
        q.expectedHandler = null
        q.expectedDueAtMs = null
        q.expectedDescription = null
    }
    q = markExchangeProgress(q, "Entered ${handler}")
    state.driverExchange = q
    scheduleDriverExchangeWatchdog()
    return q
}

def exchangeHandlerNames() {
    return [
        "driverExchangeNextDevice",
        "driverExchangeFirmwarePrep",
        "driverExchangeFirmwareBaseline",
        "driverExchangeFirmwareWaitStep",
        "driverExchangeSetGenericPhase",
        "driverExchangeCleanupPhase",
        "driverExchangeRestorePhase",
        "driverExchangePostRestorePhase",
        "driverExchangeCleanupCommandStep",
        "driverExchangePostCommandStep",
        "driverExchangeFinalizeDevice"
    ]
}

def unscheduleAllExchangeHandlers(boolean includeWatchdog = true) {
    exchangeHandlerNames().each { unschedule(it) }
    unschedule("deviceCommandTimeout")
    if (includeWatchdog) unschedule("driverExchangeWatchdog")
}

def inferExchangeContinuation(Map q) {
    q = q ?: [:]
    if (!q.currentDeviceId) return "driverExchangeNextDevice"
    if (q.activeCommandPhase?.toString() == "cleanup") return "driverExchangeCleanupCommandStep"
    if (q.activeCommandPhase?.toString() == "post-restore") return "driverExchangePostCommandStep"

    def result = getResult(q, q.currentDeviceId?.toString())
    switch (result?.phase?.toString()) {
        case "firmware-prep":
            // Pre-update probe was lost or completed without a recorded continuation. Re-capturing the
            // baseline and submitting updateFirmware is safe; a duplicate Image Notify is harmless.
            return "driverExchangeFirmwareBaseline"
        case "firmware-update":
            return "driverExchangeFirmwareWaitStep"
        case "firmware-settle":
            return "driverExchangeSetGenericPhase"
        case "set-generic":
            return result?.changedToGeneric == true ? "driverExchangeCleanupPhase" : "driverExchangeSetGenericPhase"
        case "verify-generic-and-cleanup":
            return (q.activeCommandQueue ?: []) ? "driverExchangeCleanupCommandStep" : "driverExchangeRestorePhase"
        case "restore-target":
            return "driverExchangePostRestorePhase"
        case "verify-target-and-post-restore":
            if ((result?.status ?: "").toString() == "Waiting for Zigbee data") return "driverExchangeFinalizeDevice"
            return (q.activeCommandQueue ?: []) ? "driverExchangePostCommandStep" : "driverExchangeFinalizeDevice"
        case "done":
            return "driverExchangeNextDevice"
        default:
            return null
    }
}

def invokeExchangeContinuation(String handler) {
    switch (handler) {
        case "driverExchangeNextDevice": driverExchangeNextDevice(); break
        case "driverExchangeFirmwarePrep": driverExchangeFirmwarePrep(); break
        case "driverExchangeFirmwareBaseline": driverExchangeFirmwareBaseline(); break
        case "driverExchangeFirmwareWaitStep": driverExchangeFirmwareWaitStep(); break
        case "driverExchangeSetGenericPhase": driverExchangeSetGenericPhase(); break
        case "driverExchangeCleanupPhase": driverExchangeCleanupPhase(); break
        case "driverExchangeCleanupCommandStep": driverExchangeCleanupCommandStep(); break
        case "driverExchangeRestorePhase": driverExchangeRestorePhase(); break
        case "driverExchangePostRestorePhase": driverExchangePostRestorePhase(); break
        case "driverExchangePostCommandStep": driverExchangePostCommandStep(); break
        case "driverExchangeFinalizeDevice": driverExchangeFinalizeDevice(); break
        default: log.warn "Cannot invoke unknown driver-exchange continuation '${handler}'."
    }
}

def resumeDriverExchangeQueue(String source = "manual") {
    def q = state.driverExchange ?: [:]
    if (!q.running) {
        log.warn "Resume requested, but no driver exchange queue is running."
        return
    }

    def pending = currentPendingDeviceCommand()
    if (pending) {
        q.message = "Resume requested from ${source}, but ${pending.display ?: pending.cmd} is still awaiting its callback; no duplicate command was sent."
        state.driverExchange = q
        log.warn q.message
        scheduleDriverExchangeWatchdog()
        return
    }

    String handler = q.expectedHandler?.toString() ?: inferExchangeContinuation(q)
    if (!handler) {
        q.message = "Resume requested from ${source}, but the queue phase could not be mapped safely. Cancel and manually verify the current device Type."
        state.driverExchange = q
        log.error q.message
        return
    }

    unschedule(handler)
    q.expectedHandler = null
    q.expectedDueAtMs = null
    q.expectedDescription = null
    q.watchdogRecoveries = safeInt(q.watchdogRecoveries, 0, 0, 9999) + 1
    q.message = "${source.capitalize()} recovery ${q.watchdogRecoveries}: resuming ${handler}."
    def id = q.currentDeviceId?.toString()
    if (id) {
        def result = getResult(q, id)
        result.recoveries = (result.recoveries ?: []) + [q.message]
        result.message = q.message
        q.results[id] = result
    }
    q = markExchangeProgress(q, q.message)
    state.driverExchange = q
    log.warn q.message
    invokeExchangeContinuation(handler)
}

def driverExchangeWatchdog() {
    def q = state.driverExchange ?: [:]
    if (!q.running) return

    int stallSeconds = safeInt(q.watchdogStallSeconds, 90, 60, 600)
    long nowMs = now()
    def pending = currentPendingDeviceCommand()
    if (pending) {
        long submittedAt = safeLong(pending.submittedAtMs, 0L)
        long ageMs = submittedAt > 0L ? Math.max(0L, nowMs - submittedAt) : 0L
        if (submittedAt > 0L && ageMs >= Math.max(75, stallSeconds) * 1000L) {
            log.warn "Queue watchdog found an overdue pending command after ${(ageMs / 1000L) as int}s: ${pending.display} on device ${pending.deviceId}. Recording a timeout so the queue can continue."
            clearPendingDeviceCommand(pending.token?.toString())
            recordAsyncCommandResult(false, pending as Map, "Queue watchdog received no asynchronous JSON callback after ${(ageMs / 1000L) as int} seconds.", null)
            return
        }
        scheduleDriverExchangeWatchdog()
        return
    }

    long dueAt = safeLong(q.expectedDueAtMs, 0L)
    long lastProgress = safeLong(q.lastProgressAt, 0L)
    boolean expectedOverdue = q.expectedHandler && dueAt > 0L && nowMs >= dueAt + (stallSeconds * 1000L)
    boolean noExpectedStalled = !q.expectedHandler && lastProgress > 0L && nowMs >= lastProgress + (stallSeconds * 1000L)

    if (expectedOverdue || noExpectedStalled) {
        resumeDriverExchangeQueue("watchdog")
        return
    }
    scheduleDriverExchangeWatchdog()
}

// -----------------------------------------------------------------------------
// Queue lifecycle
// -----------------------------------------------------------------------------

def startDriverExchangeQueue() {
    if (state.appInstalled != true) {
        log.error "Start refused: this app instance has not completed installation. Click Done, reopen the app, and start again."
        state.driverExchange = [
            running: false,
            completed: false,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: 0,
            index: 0,
            order: [],
            names: [:],
            results: [:],
            message: "Not started: app installation is incomplete. Click Done, reopen the app, and start again."
        ]
        return
    }

    if (state.driverExchange?.running) {
        log.warn "Start requested but queue is already running."
        return
    }

    if (!dryRun && confirmPhrase?.trim() != "EXCHANGE") {
        state.driverExchange = [
            running: false,
            completed: false,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: 0,
            index: 0,
            order: [],
            names: [:],
            results: [:],
            message: "Not started. Confirmation phrase must be exactly EXCHANGE when Dry run is off."
        ]
        log.warn state.driverExchange.message
        return
    }

    // selectedDevices is a settings value. Snapshot and deduplicate it now; every later
    // phase uses only this frozen ID list and never re-reads the selector.
    def devices = selectedDeviceList()
    if (!devices) {
        state.driverExchange = [
            running: false,
            completed: true,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: 0,
            index: 0,
            order: [],
            names: [:],
            results: [:],
            message: "No selected devices."
        ]
        return
    }

    unscheduleAllExchangeHandlers()
    clearPendingDeviceCommand()

    def order = []
    def names = [:]
    def deviceFallbacks = [:]
    def originalTypes = [:]
    def originalTypeSpecs = [:]

    devices.each { device ->
        def id = device.id.toString()
        order << id
        names[id] = device.displayName ?: device.label ?: device.name ?: id
        deviceFallbacks[id] = [
            name: device.name ?: names[id],
            label: device.label ?: "",
            deviceNetworkId: device.deviceNetworkId ?: ""
        ]
        def originalSpec = detectCurrentDriverSpec(device) ?: [:]
        originalTypes[id] = originalSpec.name ?: detectCurrentDriverName(device) ?: ""
        originalTypeSpecs[id] = originalSpec
    }

    def genericName = genericDeviceDriverName?.trim() ?: "Device"
    def genericSpec
    try {
        genericSpec = resolveGenericDriverSpec(genericName)
        if (!genericSpec?.id) throw new RuntimeException("Could not resolve temporary driver '${genericName}'.")
    } catch (Exception e) {
        state.driverExchange = [
            running: false,
            completed: false,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: order.size(),
            index: 0,
            order: order,
            names: names,
            results: [:],
            message: "Not started: ${e.message}"
        ]
        log.error state.driverExchange.message
        return
    }

    // Proven command route: asynchronous application/json POST to the hub's internal
    // web service on 127.0.0.1:8080. Commands are carried in the JSON request body.
    def commandBaseUrl = "http://127.0.0.1:8080"

    state.driverExchange = [
        running: true,
        completed: false,
        cancelled: false,
        dryRun: dryRun == true,
        startedAt: nowFormatted(),
        completedAt: null,
        total: order.size(),
        index: 0,
        currentDeviceId: null,
        order: order,
        names: names,
        deviceFallbacks: deviceFallbacks,
        originalTypes: originalTypes,
        originalTypeSpecs: originalTypeSpecs,
        targetMode: restoreMode ?: "original",
        specificTarget: targetDriverName?.trim(),
        genericDriver: genericName,
        genericDriverSpec: genericSpec,
        updatePath: normalizePath(deviceUpdatePath ?: "/device/update"),
        commandPath: normalizePath(deviceCommandPath ?: "/device/runmethod"),
        commandBaseUrl: commandBaseUrl,
        saveSettleSeconds: safeInt(saveSettleSeconds, 5, 2, 120),
        cleanupCommandSpacingSeconds: 1,
        firmwareEnabled: runFirmwareUpdateOpt != false,
        firmwareProbe: firmwareProbeOpt != false,
        firmwareMaxWaitMinutes: safeInt(firmwareMaxWaitMinutes, 30, 5, 120),
        firmwareProbeIntervalMinutes: safeInt(firmwareProbeIntervalMinutes, 5, 2, 30),
        firmwarePollSeconds: safeInt(firmwarePollSeconds, 30, 10, 120),
        firmwareMinWaitMinutes: safeInt(firmwareMinWaitMinutes, 3, 1, 30),
        firmwarePostUpdateSettleSeconds: safeInt(firmwarePostUpdateSettleSeconds, 90, 15, 600),
        firmwareProbeSettleSeconds: 20,
        firmwareTargets: parseFirmwareTargets(firmwareTargetVersions),
        continueIfFirmwareCommandFails: continueIfFirmwareCommandFails == true,
        skipWholeCycleAtTarget: skipWholeCycleAtTarget != false,
        startedAtMs: now(),
        getInfoSettleSeconds: safeInt(getInfoSettleSeconds, 15, 3, 120),
        getInfoPollSeconds: safeInt(getInfoPollSeconds, 2, 1, 15),
        getInfoMaxAttempts: safeInt(getInfoMaxAttempts, 2, 1, 5),
        getInfoVerificationMode: (getInfoVerificationMode ?: "accepted").toString(),
        postCommandSpacingSeconds: safeInt(postCommandSpacingSeconds, 5, 1, 60),
        deviceDataSettleSeconds: safeInt(deviceDataSettleSeconds, 20, 5, 180),
        betweenDeviceSeconds: safeInt(betweenDeviceSeconds, 20, 5, 600),
        watchdogStallSeconds: safeInt(watchdogStallSeconds, 90, 60, 600),
        watchdogRecoveries: 0,
        lastProgressAt: now(),
        lastProgressAtText: nowFormatted(),
        lastProgress: "Queue initialized",
        expectedHandler: null,
        expectedDueAtMs: null,
        expectedDescription: null,
        stopOnFirstFailure: stopOnFirstFailure != false,
        cleanupOptions: [
            scheduledJobs: cleanupScheduledJobsOpt == true,
            childDevices: cleanupChildDevicesOpt == true,
            currentStates: cleanupCurrentStatesOpt == true,
            stateVariables: cleanupStateVariablesOpt == true
        ],
        postOptions: [
            configureAll: runConfigureOpt != false,
            configureNoArg: runConfigureNoArgOpt == true,
            initialize: runInitializeOpt != false,
            refreshAll: runRefreshAllOpt != false,
            refresh: runRefreshOpt != false
        ],
        results: [:],
        message: dryRun ? "Dry run started. No device Type changes or commands will be posted." : "Driver exchange queue started."
    ]

    def queueText = order.collect { did -> "${names[did]} [${did}]" }.join(" | ")
    log.warn "${state.driverExchange.message} Devices=${order.size()}; Queue=${queueText}; Firmware=${state.driverExchange.firmwareEnabled ? 'updateFirmware, max ' + state.driverExchange.firmwareMaxWaitMinutes + ' min, probe=' + state.driverExchange.firmwareProbe + ', targets=' + state.driverExchange.firmwareTargets : 'skipped'}; Generic='${genericName}' [${genericSpec.id}/${genericSpec.readableType}]; RestoreMode=${state.driverExchange.targetMode}; CommandTransport=ASYNC_JSON_LOOPBACK ${commandBaseUrl}"
    scheduleDriverExchangeWatchdog()
    publishLiveStatus("Queue started (${order.size()} device(s))")

    // Begin the first phase synchronously. This both avoids an unnecessary initial scheduler
    // dependency and produces an immediate log entry. All later settle/spacing phases still use
    // runIn(), after the app has been verified as fully installed.
    driverExchangeNextDevice()
}

def cancelDriverExchangeQueue() {
    unscheduleAllExchangeHandlers()
    clearPendingDeviceCommand()

    def q = state.driverExchange ?: [:]
    q.running = false
    q.completed = false
    q.cancelled = true
    q.completedAt = nowFormatted()
    q.message = "Queue cancelled. If a device was mid-exchange, manually verify its current Type."
    state.driverExchange = q
    log.warn q.message
    publishLiveStatus("Queue cancelled")
}

def clearDriverExchangeStatus() {
    if (state.driverExchange?.running) {
        cancelDriverExchangeQueue()
    }
    state.remove("driverExchange")
}

def driverExchangeNextDevice() {
    def q = beginExchangeHandler("driverExchangeNextDevice") ?: [:]
    if (!q.running) return
    if (enableDebugLogging) log.debug "Entered driverExchangeNextDevice: index=${q.index ?: 0}, total=${q.total ?: 0}"

    def order = q.order ?: []
    int idx = safeInt(q.index, 0, 0, 99999)

    if (idx >= order.size()) {
        finishDriverExchangeQueue(q)
        return
    }

    def id = order[idx].toString()
    def result = getResult(q, id)
    result.id = id
    result.name = q.names?.get(id) ?: id
    result.startedAt = nowFormatted()
    result.startedAtMs = now()
    result.completedAtMs = null
    result.firmwareUpdateRequestedAtMs = null
    result.firmwareUpdateEndedAtMs = null
    result.status = "Starting"
    result.phase = q.firmwareEnabled ? "firmware-prep" : "set-generic"
    result.firmwareStatus = q.firmwareEnabled ? "Pending" : "Disabled"
    result.firmwareCommands = []
    result.firmwareBefore = [:]
    result.firmwareLatest = [:]
    result.originalDriver = q.originalTypes?.get(id) ?: ""
    result.originalDriverSpec = q.originalTypeSpecs?.get(id) ?: [:]
    result.genericDriver = q.genericDriver
    result.genericDriverSpec = q.genericDriverSpec
    result.targetDriver = resolveTargetDriverName(q, id, result.originalDriver)
    result.changedToGeneric = false
    result.cleanupCommands = []
    result.changedToTarget = false
    result.postRestoreCommands = []
    result.warnings = []
    result.error = null
    result.message = ""
    result.deviceDataBefore = summarizeRelevantDeviceData(id)

    q.currentDeviceId = id
    q = markExchangeProgress(q, "Starting device ${idx + 1}/${order.size()}: ${result.name} [${id}]")
    q.results = q.results ?: [:]
    q.results[id] = result
    state.driverExchange = q
    if (!q.dryRun) publishLiveStatus("Started ${idx + 1}/${order.size()}: ${result.name}")

    try {
        if (!result.targetDriver) {
            throw new RuntimeException("Could not resolve target driver. Original='${result.originalDriver}', specific='${q.specificTarget}'.")
        }

        if (q.dryRun) {
            String fwPlan = "skip the firmware phase"
            if (q.firmwareEnabled) {
                // Read-only: shows what the app can currently see. No refresh() probe is sent in a dry run.
                def sig = readFirmwareSignature(id)
                result.firmwareBefore = sig
                boolean atTarget = firmwareMatchesTargets(sig, firmwareSkipKeys(sig), q.firmwareTargets as List)
                result.firmwareStatus = atTarget ? "Would skip (at target)" : "Would update"
                if (atTarget && q.skipWholeCycleAtTarget) {
                    result.status = "Dry run"
                    result.phase = "done"
                    result.completedAt = nowFormatted()
                    result.completedAtMs = now()
                    result.message = "Would send refresh() to confirm the running version and, if it still matches a target (${firmwareSummary(sig)}), skip this device entirely."
                    q.results[id] = result
                    state.driverExchange = q
                    log.info "Dry run ${idx + 1}/${order.size()}: ${result.name} [${id}]: firmware ${firmwareSummary(sig)}; would skip entire cycle"
                    advanceToNextDevice(q)
                    return
                }
                fwPlan = atTarget ?
                    "skip updateFirmware because ${firmwareSummary(sig)} already matches a target version" :
                    "${q.firmwareProbe ? 'refresh() to re-read the running version, ' : ''}run updateFirmware (current: ${firmwareSummary(sig)}), wait up to ${q.firmwareMaxWaitMinutes} min for a new version"
            }
            result.status = "Dry run"
            result.phase = "done"
            result.completedAt = nowFormatted()
            result.completedAtMs = now()
            result.message = "Would ${fwPlan}; then change '${result.name}' [${id}] from '${result.originalDriver}' to '${q.genericDriver}', verify it, run ${cleanupPlanText(q)}Get Info, apply the selected Get Info verification, restore '${result.targetDriver}', verify it, then submit selected post-restore commands."
            q.results[id] = result
            state.driverExchange = q
            log.info "Dry run ${idx + 1}/${order.size()}: ${result.name} [${id}]: firmware ${firmwareSummary(result.firmwareBefore as Map)}; ${result.firmwareStatus}"
            advanceToNextDevice(q)
            return
        }

        if (q.firmwareEnabled) {
            result.message = "Starting firmware phase on the current driver '${result.originalDriver}'."
            q.results[id] = result
            state.driverExchange = q
            log.warn "Driver exchange ${idx + 1}/${order.size()}: ${result.name} [${id}] -> firmware update phase"
            scheduleExchangeStep(q, 1, "driverExchangeFirmwarePrep", "start firmware phase")
        } else {
            scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver")
        }
    } catch (Exception e) {
        failCurrentDevice(q, id, "Failed starting device: ${e.message}")
    }
}

// -----------------------------------------------------------------------------
// Firmware phase (runs on the device's current OEM driver)
// -----------------------------------------------------------------------------

def driverExchangeFirmwarePrep() {
    def q = beginExchangeHandler("driverExchangeFirmwarePrep") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in firmware prep phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        if (enableDebugLogging) log.debug "Firmware prep is waiting for an outstanding async callback."
        return
    }

    def result = getResult(q, id)
    result.phase = "firmware-prep"
    result.status = "Firmware: preparing"
    q.activeCommandPhase = "firmware"
    q.activeCommandIndex = 0
    q.fwWaitStartedAt = null
    q.fwLastProbeAt = null
    q.results[id] = result

    if (q.firmwareProbe) {
        // Make the driver re-read Basic cluster SW Build ID / date code so the baseline is the running
        // firmware rather than a stale state value from an earlier session.
        submitFirmwareCommand(q, id, result, [cmd: "refresh", args: [], argTypes: [], display: "refresh() pre-update version probe", kind: "pre-probe"])
    } else {
        state.driverExchange = q
        scheduleExchangeStep(q, 1, "driverExchangeFirmwareBaseline", "capture firmware baseline")
    }
}

def driverExchangeFirmwareBaseline() {
    def q = beginExchangeHandler("driverExchangeFirmwareBaseline") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in firmware baseline phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        if (enableDebugLogging) log.debug "Firmware baseline is waiting for an outstanding async callback."
        return
    }

    def result = getResult(q, id)
    def sig = readFirmwareSignature(id)
    result.firmwareBefore = sig
    result.firmwareLatest = sig
    q.activeCommandPhase = "firmware"
    log.info "Firmware baseline for ${result.name} [${id}]: ${firmwareSummary(sig)}"

    def targets = (q.firmwareTargets ?: []) as List
    if (targets && firmwareMatchesTargets(sig, firmwareSkipKeys(sig), targets) && q.skipWholeCycleAtTarget) {
        result.firmwareStatus = "Skipped (already at target)"
        result.status = "Skipped (at target)"
        result.phase = "done"
        result.completedAt = nowFormatted()
        result.completedAtMs = now()
        result.message = "Firmware ${firmwareSummary(sig)} already matches a target version; skipped the entire cycle (no driver exchange, Get Info, or post-restore commands)."
        log.info "${result.name} [${id}]: ${result.message}"
        q.activeCommandPhase = null
        q.activeCommandIndex = 0
        q.results[id] = result
        q.message = result.message
        state.driverExchange = q
        advanceToNextDevice(q, 5)
        return
    }
    if (targets && firmwareMatchesTargets(sig, firmwareSkipKeys(sig), targets)) {
        result.firmwareStatus = "Skipped (already at target)"
        result.message = "Firmware ${firmwareSummary(sig)} already matches a target version; skipping updateFirmware."
        log.info "${result.name} [${id}]: ${result.message}"
        q.activeCommandPhase = null
        q.activeCommandIndex = 0
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver (firmware already at target)")
        return
    }

    if (!firmwareConfirmedKeys(sig)) {
        result.warnings = (result.warnings ?: []) + ["Firmware baseline: the driver's fwVersion was not visible in /device/fullJson; completion detection will rely on Hubitat's softwareBuild Device Data (or the maximum wait)."]
    }
    result.status = "Firmware: submitting updateFirmware"
    q.results[id] = result
    submitFirmwareCommand(q, id, result, [cmd: "updateFirmware", args: [], argTypes: [], display: "updateFirmware", kind: "update"])
}

def driverExchangeFirmwareWaitStep() {
    def q = beginExchangeHandler("driverExchangeFirmwareWaitStep") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in firmware wait phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        // A refresh() probe is in flight; its callback reschedules this step.
        if (enableDebugLogging) log.debug "Firmware wait step is waiting for a probe callback."
        return
    }

    def result = getResult(q, id)
    result.phase = "firmware-update"
    long nowMs = now()
    long started = safeLong(q.fwWaitStartedAt, nowMs)
    if (!q.fwWaitStartedAt) q.fwWaitStartedAt = started
    long elapsedMs = Math.max(0L, nowMs - started)
    int elapsedMin = (elapsedMs / 60000L) as int
    int maxWaitMin = safeInt(q.firmwareMaxWaitMinutes, 30, 5, 120)
    int pollSeconds = safeInt(q.firmwarePollSeconds, 30, 10, 120)

    def before = (result.firmwareBefore ?: [:]) as Map
    def cur = readFirmwareSignature(id)
    result.firmwareLatest = cur

    def targets = (q.firmwareTargets ?: []) as List
    def confirmedKeys = firmwareConfirmedKeys(before)
    String detected = null

    if (confirmedKeys) {
        // The driver's own fwVersion/fwDate come from the switch's Basic cluster, i.e. the running image.
        def changedKeys = (confirmedKeys + ["fwDate"]).unique().findAll { firmwareFieldChanged(before, cur, it) }
        if (changedKeys) {
            detected = "switch reported a new running version (${changedKeys.collect { k -> k + ' ' + firmwareField(before, k) + ' → ' + firmwareField(cur, k) }.join(', ')})"
        } else if (targets && firmwareMatchesTargets(cur, confirmedKeys, targets)) {
            detected = "switch reports a target version (${firmwareSummary(cur)})"
        }
    } else {
        // fwVersion is not visible. Fall back to Hubitat's own softwareBuild Device Data, but only after a
        // minimum time so a value written at the start of the OTA session is not mistaken for completion.
        boolean minElapsed = elapsedMs >= safeInt(q.firmwareMinWaitMinutes, 3, 1, 30) * 60000L
        boolean platformChanged = firmwareFieldChanged(before, cur, "softwareBuild")
        boolean platformTarget = targets && firmwareMatchesTargets(cur, ["softwareBuild"], targets)
        def curConfirmedKeys = firmwareConfirmedKeys(cur)
        if (targets && curConfirmedKeys && firmwareMatchesTargets(cur, curConfirmedKeys, targets)) {
            // fwVersion became visible after a probe and already equals a target: device-confirmed.
            detected = "switch reports a target version (${firmwareSummary(cur)})"
        } else if (minElapsed && (platformChanged || platformTarget)) {
            detected = "Hubitat softwareBuild changed (${firmwareField(before, 'softwareBuild') ?: '?'} → ${firmwareField(cur, 'softwareBuild') ?: '?'})"
        }
    }

    if (detected) {
        int settle = safeInt(q.firmwarePostUpdateSettleSeconds, 90, 15, 600)
        result.firmwareStatus = "Updated"
        result.firmwareUpdateDetectedAt = nowFormatted()
        result.firmwareUpdateEndedAtMs = now()
        result.firmwareUpdateMinutes = elapsedMin
        result.phase = "firmware-settle"
        result.status = "Firmware updated"
        result.message = "Firmware update detected after ~${elapsedMin} min: ${detected}. Waiting ${settle}s for reboot/rejoin before the Type change."
        q.message = result.message
        q.results[id] = result
        state.driverExchange = q
        log.warn "${result.name} [${id}]: ${result.message}"
        scheduleExchangeStep(q, settle, "driverExchangeSetGenericPhase", "change to temporary Device driver after firmware update")
        return
    }

    if (elapsedMs >= maxWaitMin * 60000L) {
        def msg = "No new firmware version was detected within ${maxWaitMin} min (current: ${firmwareSummary(cur)}). The update may have been unavailable, failed, or still be running; continuing with the driver exchange. Get Info will show the running firmware."
        result.firmwareStatus = "No change detected"
        result.firmwareUpdateEndedAtMs = now()
        result.warnings = (result.warnings ?: []) + ["Firmware: ${msg}"]
        result.status = "Firmware wait timed out"
        result.message = msg
        q.message = msg
        q.results[id] = result
        state.driverExchange = q
        log.warn "${result.name} [${id}]: ${msg}"
        scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver after firmware timeout")
        return
    }

    long probeIntervalMs = safeInt(q.firmwareProbeIntervalMinutes, 5, 2, 30) * 60000L
    long lastProbe = safeLong(q.fwLastProbeAt, started)
    if (q.firmwareProbe && nowMs - lastProbe >= probeIntervalMs) {
        result.status = "Firmware: probing version"
        q.results[id] = result
        submitFirmwareCommand(q, id, result, [cmd: "refresh", args: [], argTypes: [], display: "refresh() version probe @${elapsedMin}m", kind: "probe"])
        return
    }

    result.status = "Firmware: waiting"
    result.message = "Waiting for firmware update: ${elapsedMin}/${maxWaitMin} min; ${firmwareSummary(cur)}."
    q.message = result.message
    q.results[id] = result
    state.driverExchange = q
    if (enableDebugLogging) log.debug "${result.name} [${id}]: ${result.message}"
    scheduleExchangeStep(q, pollSeconds, "driverExchangeFirmwareWaitStep", "poll firmware status")
}

def submitFirmwareCommand(Map q, String id, Map result, Map spec) {
    int idx = safeInt(q.activeCommandIndex, 0, 0, 999)
    q.activeCommandPhase = "firmware"
    result.message = "Submitting ${spec.display}."
    q.results[id] = result
    q = markExchangeProgress(q, result.message)
    state.driverExchange = q
    try {
        submitDeviceCommandAsync(id, spec, "firmware", idx)
    } catch (Exception e) {
        recordAsyncCommandResult(false, [
            deviceId: id,
            phase: "firmware",
            index: idx,
            kind: spec.kind?.toString(),
            display: spec.display?.toString(),
            cmd: spec.cmd?.toString()
        ], "Async submission failed: ${e.message}", null)
    }
}

def handleFirmwareCommandResult(Map q, Map result, Map pending, boolean success, String errorText) {
    def id = result.id?.toString() ?: q.currentDeviceId?.toString()
    def display = pending?.display?.toString() ?: pending?.cmd?.toString() ?: "command"
    String kind = pending?.kind?.toString() ?: ""
    int probeSettle = safeInt(q.firmwareProbeSettleSeconds, 20, 5, 120)

    result.firmwareCommands = (result.firmwareCommands ?: []) + ["${display}${success ? '' : ' (failed)'}"]

    switch (kind) {
        case "pre-probe":
            if (!success) {
                result.warnings = (result.warnings ?: []) + ["Firmware: ${display} failed (${errorText}); the baseline may be stale."]
                log.warn "${result.name} [${id}]: ${display} failed: ${errorText}"
            }
            result.message = "${display} ${success ? 'accepted' : 'failed'}; waiting ${probeSettle}s for the switch to answer, then capturing the firmware baseline."
            q.message = result.message
            q.results[id] = result
            state.driverExchange = q
            scheduleExchangeStep(q, probeSettle, "driverExchangeFirmwareBaseline", "capture firmware baseline")
            return

        case "update":
            if (!success) {
                def msg = "updateFirmware was rejected: ${errorText}"
                result.firmwareStatus = "Command failed"
                if (q.continueIfFirmwareCommandFails) {
                    result.warnings = (result.warnings ?: []) + ["Firmware: ${msg}. Continuing with the driver exchange."]
                    result.message = "${msg}. Continuing with the driver exchange."
                    q.activeCommandPhase = null
                    q.activeCommandIndex = 0
                    q.results[id] = result
                    state.driverExchange = q
                    log.warn "${result.name} [${id}]: ${result.message}"
                    scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver after firmware command failure")
                } else {
                    q.results[id] = result
                    state.driverExchange = q
                    failCurrentDevice(q, id, "${msg}. The device is still on its original driver.")
                }
                return
            }
            q.fwWaitStartedAt = now()
            q.fwLastProbeAt = now()
            result.phase = "firmware-update"
            result.status = "Firmware: waiting"
            result.firmwareStatus = "Update requested"
            result.firmwareUpdateRequestedAt = nowFormatted()
            result.firmwareUpdateRequestedAtMs = now()
            result.message = "updateFirmware accepted. Waiting up to ${q.firmwareMaxWaitMinutes} min for a new version" + (q.firmwareProbe ? "; refresh() probe every ${q.firmwareProbeIntervalMinutes} min." : " (probing disabled).")
            q.message = result.message
            q.results[id] = result
            state.driverExchange = q
            log.warn "${result.name} [${id}]: ${result.message}"
            scheduleExchangeStep(q, safeInt(q.firmwarePollSeconds, 30, 10, 120), "driverExchangeFirmwareWaitStep", "poll firmware status")
            return

        default:
            // In-wait probe. A failed probe is only a warning; the wait continues.
            q.fwLastProbeAt = now()
            if (!success) {
                result.warnings = (result.warnings ?: []) + ["Firmware: ${display} failed (${errorText})."]
                log.warn "${result.name} [${id}]: ${display} failed: ${errorText}"
            }
            result.message = "${display} ${success ? 'accepted' : 'failed'}; checking the reported version in ${probeSettle}s."
            q.message = result.message
            q.results[id] = result
            state.driverExchange = q
            scheduleExchangeStep(q, probeSettle, "driverExchangeFirmwareWaitStep", "check firmware after probe")
            return
    }
}

// -----------------------------------------------------------------------------
// Driver exchange phases
// -----------------------------------------------------------------------------

def driverExchangeSetGenericPhase() {
    def q = beginExchangeHandler("driverExchangeSetGenericPhase") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in set-generic phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        if (enableDebugLogging) log.debug "Set-generic phase is waiting for an outstanding async callback."
        return
    }

    def result = getResult(q, id)
    q.activeCommandPhase = null
    q.activeCommandIndex = 0
    result.phase = "set-generic"
    // Re-capture after the firmware phase so Get Info "changed" verification compares against
    // post-update Device Data instead of being satisfied by the firmware update itself.
    result.deviceDataBefore = summarizeRelevantDeviceData(id, true)
    int pos = safeInt(q.index, 0, 0, 99999) + 1
    int total = (q.order ?: []).size()

    try {
        log.warn "Driver exchange ${pos}/${total}: ${result.name} [${id}] -> '${q.genericDriver}'"
        def saveInfo = changeDeviceDriverById(id, result.name, q.deviceFallbacks?.get(id) ?: [:], q.genericDriver, q.genericDriverSpec, q.updatePath)
        result.changedToGeneric = true
        result.genericSave = saveInfo
        result.status = "Generic driver posted"
        result.message = "Waiting ${q.saveSettleSeconds}s, then verifying the actual Type before Get Info."
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, safeInt(q.saveSettleSeconds, 5, 2, 120), "driverExchangeCleanupPhase", "verify temporary Device driver before Get Info")
    } catch (Exception e) {
        failCurrentDevice(q, id, "Failed setting generic driver: ${e.message}")
    }
}

def driverExchangeCleanupPhase() {
    def q = beginExchangeHandler("driverExchangeCleanupPhase") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in cleanup phase.")
        return
    }

    def result = getResult(q, id)
    result.phase = "verify-generic-and-cleanup"

    try {
        result.genericVerifiedSpec = verifyCurrentDriverSpec(id, q.genericDriverSpec ?: result.genericDriverSpec, "temporary Device driver")
        fetchDeviceDetailHtml(id, "temporary Device driver", true)
        result.status = "Generic driver verified"
        result.cleanupCommands = []
        result.cleanupSkipped = []
        result.cleanupErrors = []

        q.activeCommandPhase = "cleanup"
        q.activeCommandIndex = 0
        q.fingerprintVerifyStartedAt = null
        q.fingerprintGetInfoAttempts = 0
        q.activeCommandQueue = buildCleanupCommandQueue(q)
        q.message = q.activeCommandQueue ?
            "Temporary Device Type verified. Running ${q.activeCommandQueue.size() > 1 ? (q.activeCommandQueue.size() - 1) + ' cleanup command(s), then ' : ''}Get Info through the asynchronous JSON loopback command route." :
            "Temporary Device Type verified. No Get Info command queued; restoring the target driver."
        result.message = q.message
        q.results[id] = result
        state.driverExchange = q

        if (q.activeCommandQueue) {
            scheduleExchangeStep(q, 1, "driverExchangeCleanupCommandStep", "run cleanup command 1/${q.activeCommandQueue.size()}")
        } else {
            scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
        }
    } catch (Exception e) {
        failCurrentDevice(q, id, "Get Info blocked because the temporary Type could not be verified: ${e.message}")
    }
}

def driverExchangeCleanupCommandStep() {
    def q = beginExchangeHandler("driverExchangeCleanupCommandStep") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in cleanup command phase.")
        return
    }

    def result = getResult(q, id)
    def queue = q.activeCommandQueue ?: []
    int idx = safeInt(q.activeCommandIndex, 0, 0, 999)

    if (idx >= queue.size()) {
        result.status = (result.cleanupErrors ?: []) ? "Get Info completed with errors" : "Checking Get Info result"

        // Read fresh fullJson and fetch the Device Detail HTML as a supplemental source.
        // This server-side GET does not execute the browser page's JavaScript.
        result.deviceDataAfterGetInfo = readRelevantDeviceDataFresh(id)
        String verifyMode = (q.getInfoVerificationMode ?: "accepted").toString()
        boolean dataChanged = relevantDeviceDataChanged(result.deviceDataBefore as Map, result.deviceDataAfterGetInfo as Map)
        def inClusters = relevantDeviceDataValue(result.deviceDataAfterGetInfo as Map, "inClusters")

        boolean verified = false
        String verifyDescription
        switch (verifyMode) {
            case "changed":
                // A device already on current firmware re-reports identical values, so "no change" is
                // normal there. Also accept Device Data that agrees with the version the switch reported.
                def fwSig = readFirmwareSignature(id)
                def swBuild = firmwareField(fwSig, "softwareBuild")
                // If cleanup deleted the driver's state, fall back to the version captured in the firmware phase.
                def fwVer = firmwareField(fwSig, "fwVersion") ?: firmwareField(fwSig, "firmwareVersion") ?:
                    firmwareField(result.firmwareLatest as Map, "fwVersion") ?: firmwareField(result.firmwareBefore as Map, "fwVersion")
                boolean fwConsistent = swBuild != null && fwVer != null && normalizeFirmwareValue(swBuild) == normalizeFirmwareValue(fwVer)
                verified = dataChanged || fwConsistent
                if (!dataChanged && fwConsistent) {
                    log.info "Get Info verification for ${result.name} [${id}]: no Device Data change, but softwareBuild=${swBuild} matches the switch-reported fwVersion=${fwVer}; accepting."
                }
                verifyDescription = "a relevant Device Data change, or softwareBuild matching the switch-reported fwVersion"
                break
            case "inClusters":
                verified = inClusters != null
                verifyDescription = "In Clusters"
                break
            default:
                // Generic mode: an HTTP success is sufficient. A visible data change is
                // useful corroboration but is not universally possible or required.
                verified = dataChanged || inClusters != null
                verifyDescription = "a visible Device Data change"
                break
        }

        if (verified) {
            log.info "Get Info verification for ${result.name} [${id}] (${verifyMode}) succeeded; Device Data=${result.deviceDataAfterGetInfo}"
            q.fingerprintVerifyStartedAt = null
            result.getInfoVerified = true
            result.getInfoVerificationMode = verifyMode
            result.message = "Get Info phase finished. Restoring target driver '${result.targetDriver}'."
            q.results[id] = result
            q.activeCommandQueue = []
            q.activeCommandIndex = 0
            q.activeCommandPhase = null
            q.message = result.message
            state.driverExchange = q
            scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
            return
        }

        long started = safeLong(q.fingerprintVerifyStartedAt, now())
        long elapsedMs = Math.max(0L, now() - started)
        int timeoutSeconds = safeInt(q.getInfoSettleSeconds, 15, 3, 120)
        int pollSeconds = safeInt(q.getInfoPollSeconds, 2, 1, 15)
        int attempts = safeInt(q.fingerprintGetInfoAttempts, 1, 1, 5)
        int maxAttempts = safeInt(q.getInfoMaxAttempts, 2, 1, 5)

        if (elapsedMs < timeoutSeconds * 1000L) {
            int elapsedSeconds = Math.max(0, (elapsedMs / 1000L) as int)
            q.message = "Get Info attempt ${attempts}/${maxAttempts}: waiting for ${verifyDescription} (${elapsedSeconds}/${timeoutSeconds}s)."
            q.results[id] = result
            state.driverExchange = q
            if (enableDebugLogging) log.debug q.message
            scheduleExchangeStep(q, pollSeconds, "driverExchangeCleanupCommandStep", "poll Get Info verification")
            return
        }

        // The generic mode deliberately does not turn device-specific fingerprint fields
        // into a failure. Some Zigbee devices omit Out Clusters, and fullJson may not expose
        // every field displayed by every Device Detail implementation.
        if (verifyMode == "accepted") {
            def msg = "Get Info returned HTTP success, but no relevant Device Data change was visible through the internal data endpoints after ${timeoutSeconds}s. Continuing because generic verification does not require device-specific fingerprint fields."
            result.warnings = (result.warnings ?: []) + [msg]
            result.getInfoVerified = false
            result.getInfoVerificationMode = verifyMode
            log.warn "${result.name} [${id}]: ${msg}"
            result.message = "Get Info phase finished with a verification warning. Restoring target driver '${result.targetDriver}'."
            q.results[id] = result
            q.activeCommandQueue = []
            q.activeCommandIndex = 0
            q.activeCommandPhase = null
            q.fingerprintVerifyStartedAt = null
            q.message = result.message
            state.driverExchange = q
            scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
            return
        }

        if (attempts < maxAttempts) {
            q.fingerprintVerifyStartedAt = null
            // Get Info is the final queue entry. Re-run only that command; do not repeat deletions.
            q.activeCommandIndex = Math.max(0, queue.size() - 1)
            q.message = "Get Info attempt ${attempts}/${maxAttempts} did not produce ${verifyDescription}; retrying Get Info."
            q.results[id] = result
            state.driverExchange = q
            log.warn q.message
            scheduleExchangeStep(q, 1, "driverExchangeCleanupCommandStep", "continue cleanup queue")
            return
        }

        def msg = "Get Info returned HTTP success on ${attempts} attempt(s), but strict verification did not find ${verifyDescription} after ${timeoutSeconds}s per attempt."
        result.cleanupErrors = result.cleanupErrors ?: []
        result.cleanupErrors << [command: "getInfo verification", error: msg]
        result.warnings = (result.warnings ?: []) + ["Get Info warning: verification: ${msg}"]
        log.warn "Get Info verification failed for ${result.name} [${id}]: ${msg} Restoring the original driver for safety."

        result.message = "Get Info phase finished. Restoring target driver '${result.targetDriver}'."
        q.results[id] = result
        q.activeCommandQueue = []
        q.activeCommandIndex = 0
        q.activeCommandPhase = null
        q.fingerprintVerifyStartedAt = null
        q.message = result.message
        state.driverExchange = q
        scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
        return
    }

    def pendingCommand = currentPendingDeviceCommand()
    if (pendingCommand) {
        if (enableDebugLogging) log.debug "Cleanup command step is waiting for async callback token=${pendingCommand.token}."
        return
    }

    def spec = queue[idx] ?: [:]
    result.status = spec.cmd?.toString() == "getInfo" ? "Running Get Info" : "Running cleanup"
    result.message = "Submitting Get Info command ${idx + 1}/${queue.size()}: ${spec.display ?: spec.cmd}."
    q.results[id] = result
    q = markExchangeProgress(q, result.message)
    state.driverExchange = q
    try {
        submitDeviceCommandAsync(id, spec, "cleanup", idx)
    } catch (Exception e) {
        recordAsyncCommandResult(false, [
            deviceId: id,
            phase: "cleanup",
            index: idx,
            display: spec.display?.toString(),
            cmd: spec.cmd?.toString()
        ], "Async submission failed: ${e.message}", null)
    }
}

def driverExchangeRestorePhase() {
    def q = beginExchangeHandler("driverExchangeRestorePhase") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in restore phase.")
        return
    }

    def result = getResult(q, id)
    result.phase = "restore-target"

    try {
        if (!result.targetDriver) throw new RuntimeException("No target driver name.")

        log.warn "Restoring ${result.name} [${id}] -> '${result.targetDriver}'"
        def targetSpec = resolveTargetDriverSpec(q, id, result.targetDriver, result.originalDriverSpec)
        if (!targetSpec?.id) throw new RuntimeException("Could not resolve target driver '${result.targetDriver}' to a deviceTypeId.")
        def saveInfo = changeDeviceDriverById(id, result.name, q.deviceFallbacks?.get(id) ?: [:], result.targetDriver, targetSpec, q.updatePath)
        result.targetDriverSpec = targetSpec
        result.changedToTarget = true
        result.targetSave = saveInfo
        result.status = "Target driver posted"
        result.message = "Waiting ${q.saveSettleSeconds}s, then verifying the actual restored Type before commands."
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, safeInt(q.saveSettleSeconds, 5, 2, 120), "driverExchangePostRestorePhase", "verify restored target driver")
    } catch (Exception e) {
        failCurrentDevice(q, id, "Failed restoring target driver: ${e.message}")
    }
}

def driverExchangePostRestorePhase() {
    def q = beginExchangeHandler("driverExchangePostRestorePhase") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in post-restore phase.")
        return
    }

    def result = getResult(q, id)
    result.phase = "verify-target-and-post-restore"

    try {
        result.targetVerifiedSpec = verifyCurrentDriverSpec(id, result.targetDriverSpec, "restored target driver")
        fetchDeviceDetailHtml(id, "restored target driver", true)
        result.status = "Target driver verified"
        result.postRestoreCommands = []
        result.postRestoreSkipped = []
        result.postRestoreErrors = []

        q.activeCommandPhase = "post-restore"
        q.activeCommandIndex = 0
        q.activeCommandQueue = buildPostRestoreCommandQueue(q)
        q.message = q.activeCommandQueue ?
            "Restored Type verified. Running ${q.activeCommandQueue.size()} post-restore command(s) through the asynchronous JSON loopback command route." :
            "Restored Type verified. No post-restore commands selected."
        result.message = q.message
        q.results[id] = result
        state.driverExchange = q

        if (q.activeCommandQueue) {
            scheduleExchangeStep(q, 1, "driverExchangePostCommandStep", "run post-restore command 1/${q.activeCommandQueue.size()}")
        } else {
            scheduleExchangeStep(q, 1, "driverExchangeFinalizeDevice", "finalize current device")
        }
    } catch (Exception e) {
        failCurrentDevice(q, id, "Post-restore blocked because the restored Type could not be verified: ${e.message}")
    }
}

def driverExchangePostCommandStep() {
    def q = beginExchangeHandler("driverExchangePostCommandStep") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in post-restore command phase.")
        return
    }

    def result = getResult(q, id)
    def queue = q.activeCommandQueue ?: []
    int idx = safeInt(q.activeCommandIndex, 0, 0, 999)

    if (idx >= queue.size()) {
        q.activeCommandQueue = []
        q.activeCommandIndex = 0
        q.activeCommandPhase = null
        result.status = (result.postRestoreErrors ?: []) ? "Post-restore completed with errors" : "Waiting for Zigbee data"
        result.message = "Post-restore command phase finished. Waiting ${q.deviceDataSettleSeconds}s for Zigbee replies and Device Data updates."
        q.results[id] = result
        q.message = result.message
        state.driverExchange = q
        scheduleExchangeStep(q, safeInt(q.deviceDataSettleSeconds, 20, 5, 180), "driverExchangeFinalizeDevice", "final Device Data settle")
        return
    }

    def pendingCommand = currentPendingDeviceCommand()
    if (pendingCommand) {
        if (enableDebugLogging) log.debug "Post-restore command step is waiting for async callback token=${pendingCommand.token}."
        return
    }

    def spec = queue[idx] ?: [:]
    result.status = "Running post-restore commands"
    result.message = "Submitting post-restore command ${idx + 1}/${queue.size()}: ${spec.display ?: spec.cmd}."
    q.results[id] = result
    q = markExchangeProgress(q, result.message)
    state.driverExchange = q
    try {
        submitDeviceCommandAsync(id, spec, "post-restore", idx)
    } catch (Exception e) {
        recordAsyncCommandResult(false, [
            deviceId: id,
            phase: "post-restore",
            index: idx,
            display: spec.display?.toString(),
            cmd: spec.cmd?.toString()
        ], "Async submission failed: ${e.message}", null)
    }
}

def driverExchangeFinalizeDevice() {
    def q = beginExchangeHandler("driverExchangeFinalizeDevice") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in finalization phase.")
        return
    }

    def result = getResult(q, id)
    result.deviceDataAfter = summarizeRelevantDeviceData(id)
    if (enableDebugLogging) {
        log.debug "Device Data summary before for ${result.name} [${id}]: ${result.deviceDataBefore ?: '[not exposed by fullJson]'}"
        log.debug "Device Data summary after for ${result.name} [${id}]: ${result.deviceDataAfter ?: '[not exposed by fullJson]'}"
    }

    def cleanupErrors = result.cleanupErrors ?: []
    def postErrors = result.postRestoreErrors ?: []
    if (cleanupErrors) {
        def failedNames = cleanupErrors.collect { it.command }
        failCurrentDevice(q, id, "Original driver was restored and verified, but a cleanup/Get Info step or its verification failed: ${failedNames.join(', ')}")
        return
    }

    result.status = "Completed"
    result.phase = "done"
    result.completedAt = nowFormatted()
    result.completedAtMs = now()
    if (postErrors) {
        def warnedNames = postErrors.collect { it.command }
        result.message = "Completed with post-restore warnings: the firmware phase, driver exchange, Get Info, and original-driver restoration succeeded, but these optional post-restore commands failed: ${warnedNames.join(', ')}"
        log.warn result.message
    } else {
        result.message = result.getInfoVerified == true ? "Completed: both Type changes and every selected command succeeded, with Get Info corroborated by the selected verification mode." : "Completed with warning: both Type changes and every selected command succeeded, but Get Info produced no Device Data change visible through the internal verification endpoints."
    }
    if (q.firmwareEnabled) {
        def fwNow = readFirmwareSignature(id)
        result.firmwareAfter = fwNow
        result.message = "Firmware: ${result.firmwareStatus ?: 'n/a'} (now ${firmwareSummary(fwNow)}). " + result.message
    }
    q.results[id] = result
    q.message = result.message
    state.driverExchange = q
    advanceToNextDevice(q)
}

def advanceToNextDevice(q, Integer delayOverride = null) {
    q = q ?: (state.driverExchange ?: [:])
    int idx = safeInt(q.index, 0, 0, 99999)
    q.index = idx + 1
    q.currentDeviceId = null
    q.activeCommandQueue = []
    q.activeCommandIndex = 0
    q.activeCommandPhase = null
    q.pendingCommand = null
    clearPendingDeviceCommand()
    q = markExchangeProgress(q, "Advanced beyond device ${idx + 1}")
    state.driverExchange = q

    if (q.index >= (q.order ?: []).size()) {
        finishDriverExchangeQueue(q)
    } else {
        def doneResult = q.results?.get(q.order[idx]?.toString()) ?: [:]
        if (!q.dryRun) publishLiveStatus("${doneResult.status ?: 'Finished'} ${idx + 1}/${(q.order ?: []).size()}: ${doneResult.name ?: ''}")
        scheduleExchangeStep(q, delayOverride != null ? Math.max(1, delayOverride) : safeInt(q.betweenDeviceSeconds, 20, 5, 600), "driverExchangeNextDevice", "start next device")
    }
}

def failCurrentDevice(q, id, message) {
    q = q ?: (state.driverExchange ?: [:])
    id = id?.toString() ?: q.currentDeviceId?.toString()

    if (id) {
        def result = getResult(q, id)
        result.status = "Failed"
        result.phase = result.phase ?: "failed"
        result.error = message
        result.message = message
        result.completedAt = nowFormatted()
        result.completedAtMs = now()
        q.results = q.results ?: [:]
        q.results[id] = result
    }

    log.error message

    if (q.stopOnFirstFailure != false) {
        q.running = false
        q.completed = false
        q.cancelled = false
        q.completedAt = nowFormatted()
        q.message = "Stopped on first failure: ${message}"
        state.driverExchange = q
        unscheduleAllExchangeHandlers()
        clearPendingDeviceCommand()
        publishLiveStatus("Stopped on failure")
    } else {
        advanceToNextDevice(q)
    }
}

def finishDriverExchangeQueue(q = null) {
    q = q ?: (state.driverExchange ?: [:])
    unschedule("driverExchangeWatchdog")
    unschedule("deviceCommandTimeout")
    clearPendingDeviceCommand()
    q.running = false
    q.completed = true
    q.cancelled = false
    q.completedAt = nowFormatted()
    q.completedAtMs = now()

    def results = q.results ?: [:]
    int completed = results.values().count { (it.status ?: "") == "Completed" || (it.status ?: "") == "Dry run" }
    int failed = results.values().count { (it.status ?: "") == "Failed" }
    int warned = results.values().count { (it.warnings ?: []).size() > 0 }
    int fwUpdated = results.values().count { (it.firmwareStatus ?: "") == "Updated" }
    int fwSkipped = results.values().count { (it.firmwareStatus ?: "").toString().startsWith("Skipped") || (it.firmwareStatus ?: "") == "Would skip (at target)" }
    int fwNoChange = results.values().count { (it.firmwareStatus ?: "") == "No change detected" }
    int skippedWhole = results.values().count { (it.status ?: "") == "Skipped (at target)" }
    String fwText = q.firmwareEnabled ? " Firmware: updated ${fwUpdated}, ${q.dryRun ? 'would skip' : 'skipped'} ${fwSkipped}, no change detected ${fwNoChange}." : ""

    q.message = q.dryRun ?
        "Dry run complete. Devices inspected: ${completed}/${safeInt(q.total, 0)}; failures: ${failed}; warnings: ${warned}.${fwText}" :
        "Driver exchange complete. Completed: ${completed}/${safeInt(q.total, 0)}; skipped at target: ${skippedWhole}; failures: ${failed}; warnings: ${warned}.${fwText} Elapsed: ${formatDuration(safeLong(q.completedAtMs, now()) - safeLong(q.startedAtMs, now()))}."

    state.driverExchange = q
    log.warn q.message
    publishLiveStatus(q.dryRun ? "Dry run complete" : "Queue complete")
}

// -----------------------------------------------------------------------------
// Driver change internals
// -----------------------------------------------------------------------------

/*
 * v1.06 note:
 * The visible Device Detail page can be Vue/JSON-backed and may not contain a
 * scrapeable old-style <form>. For that reason this version uses the known
 * internal update pattern:
 *   GET  /device/fullJson/[id]
 *   POST /device/update with form fields including deviceTypeId and
 *        deviceTypeReadableType.
 * These endpoints are unsupported and may change with Hubitat firmware.
 */

def changeDeviceDriverById(String deviceId, String deviceName, Map fallback, String targetDriverDisplayName, Map driverSpec = null, String updatePath = null) {
    if (!deviceId) throw new RuntimeException("No device ID supplied.")
    def target = targetDriverDisplayName?.trim()
    if (!target) throw new RuntimeException("No target driver name supplied.")

    def spec = driverSpec ?: findDriverTypeByName(target)
    if (!spec?.id) {
        throw new RuntimeException("Could not resolve driver '${target}' to a deviceTypeId. ${driverCatalogSummaryForLog(target)}")
    }

    spec = normalizeDriverSpec(spec)
    def body = buildDeviceUpdateBody(deviceId, fallback ?: [:], spec)
    def path = normalizePath(updatePath ?: deviceUpdatePath ?: "/device/update")

    if (logDriverCatalogDebug || enableDebugLogging) {
        log.debug "Posting driver change for ${deviceName ?: deviceId} [${deviceId}] to '${target}' using deviceTypeId=${spec.id}, readableType=${spec.readableType}, matchedName='${spec.name}', path=${path}"
        log.debug "Device update body keys: ${body.keySet().sort().join(', ')}"
    }

    def resp = hubInternalPostForm(path, body, 60)
    assertSuccessfulInternalResponse(resp, "Type update for ${deviceName ?: deviceId} to '${target}'")
    return [
        method: "device-update",
        path: path,
        deviceTypeId: spec.id,
        deviceTypeReadableType: spec.readableType,
        matchedName: spec.name ?: target,
        status: resp?.status,
        responsePreview: resp?.data?.toString()?.take(200)
    ]
}

def resolveGenericDriverSpec(String genericName) {
    def overrideId = genericDeviceTypeIdOverride?.toString()?.trim()
    def overrideReadable = genericDeviceTypeReadableTypeOverride?.toString()?.trim()
    if (overrideId) {
        return normalizeDriverSpec([
            id: overrideId,
            readableType: overrideReadable ?: null,
            name: genericName ?: "Device",
            source: "manual override"
        ])
    }
    return findDriverTypeByName(genericName ?: "Device", "System")
}


def resolveTargetDriverName(q, String id, String originalName) {
    def mode = q?.targetMode ?: "original"
    if (mode == "specific") {
        return q?.specificTarget?.toString()?.trim()
    }

    // In original-restore mode, keep the captured display name for status/dry-run text.
    // The actual restore phase prefers the captured original deviceTypeId via
    // resolveTargetDriverSpec(...), which is more reliable than matching this string.
    return originalName?.toString()?.trim()
}

def resolveTargetDriverSpec(q, String id, String targetName, Map originalSpec = null) {
    if ((q?.targetMode ?: "original") == "original" && originalSpec?.id) {
        return normalizeDriverSpec(originalSpec)
    }

    def overrideId = targetDeviceTypeIdOverride?.toString()?.trim()
    def overrideReadable = targetDeviceTypeReadableTypeOverride?.toString()?.trim()
    if (overrideId) {
        return normalizeDriverSpec([
            id: overrideId,
            readableType: overrideReadable ?: null,
            name: targetName,
            source: "manual override"
        ])
    }

    // For restoreMode=original, this is a fallback if fullJson did not expose the
    // original deviceTypeId. For restoreMode=specific, it resolves the user-entered name.
    return findDriverTypeByName(targetName, null)
}

def normalizeDriverSpec(Map spec) {
    if (!spec) return [:]
    def readable = spec.readableType?.toString()?.trim()
    if (!readable) readable = inferReadableTypeFromSource(spec.source)
    return [
        id: spec.id?.toString()?.trim(),
        readableType: readable,
        name: spec.name?.toString()?.trim(),
        source: spec.source?.toString()?.trim()
    ]
}

def inferReadableTypeFromSource(source) {
    def src = source?.toString()?.toLowerCase() ?: ""
    if (src.contains("userdevicetypes") || src.contains("user")) return "User"
    return "System"
}

def buildDeviceUpdateBody(String deviceId, Map fallback, Map driverSpec) {
    def full = getDeviceFullJsonMap(deviceId)
    def d = extractDeviceNode(full)

    def body = [:]
    body["id"] = deviceId
    body["version"] = formValue(pickValue(full, d, ["version"], "0"))
    body["name"] = formValue(pickValue(full, d, ["name"], fallback?.name ?: fallback?.label ?: deviceId))
    body["label"] = formValue(pickValue(full, d, ["label"], fallback?.label ?: ""))
    body["zigbeeId"] = formValue(pickValue(full, d, ["zigbeeId", "zigbeeID", "zigbee.id"], ""))
    body["maxEvents"] = formValue(pickValue(full, d, ["maxEvents", "eventHistorySize", "eventsMax", "eventHistoryLimit"], ""))
    body["maxStates"] = formValue(pickValue(full, d, ["maxStates", "stateHistorySize", "statesMax", "stateHistoryLimit"], ""))
    body["spammyThreshold"] = formValue(pickValue(full, d, ["spammyThreshold", "tooManyEventsThreshold"], ""))
    body["deviceNetworkId"] = formValue(pickValue(full, d, ["deviceNetworkId", "dni"], fallback?.deviceNetworkId ?: ""))
    body["deviceTypeId"] = driverSpec.id.toString()
    body["deviceTypeReadableType"] = (driverSpec.readableType ?: "System").toString()
    body["roomId"] = formValue(pickValue(full, d, ["roomId", "room.id"], "0"))
    body["meshEnabled"] = formValue(pickValue(full, d, ["meshEnabled", "hubMeshEnabled"], "false"))
    body["retryEnabled"] = formValue(pickValue(full, d, ["retryEnabled", "commandRetryEnabled"], "false"))
    body["meshFullSync"] = checkboxValue(pickValue(full, d, ["meshFullSync"], "false"))
    body["homeKitEnabled"] = formValue(pickValue(full, d, ["homeKitEnabled"], "false"))
    body["locationId"] = formValue(pickValue(full, d, ["locationId", "location.id"], ""))
    body["hubId"] = formValue(pickValue(full, d, ["hubId", "hub.id"], ""))
    body["groupId"] = formValue(pickValue(full, d, ["groupId", "group.id"], "0"))
    body["dashboardIds"] = formValue(pickValue(full, d, ["dashboardIds", "dashboards", "dashboardId"], ""))
    body["tags"] = formValue(pickValue(full, d, ["tags"], ""))
    body["defaultIcon"] = formValue(pickValue(full, d, ["defaultIcon", "icon"], ""))
    body["notes"] = formValue(pickValue(full, d, ["notes", "note"], ""))
    body["controllerType"] = formValue(pickValue(full, d, ["controllerType"], ""))

    def missing = ["id", "version", "deviceNetworkId", "deviceTypeId"].findAll { !body[it]?.toString() }
    if (missing) {
        throw new RuntimeException("Cannot build /device/update body; missing required field(s): ${missing.join(', ')}")
    }

    def softMissing = ["locationId", "hubId"].findAll { !body[it]?.toString() }
    if (softMissing && (enableDebugLogging || logDriverCatalogDebug)) {
        log.warn "Device update body missing optional-but-expected field(s): ${softMissing.join(', ')} for ${deviceId}"
    }

    return body
}

def getDeviceFullJsonMap(String deviceId, boolean bypassCache = false) {
    def query = bypassCache ? ["_": now().toString()] : null
    def raw = hubInternalGet("/device/fullJson/${deviceId}", query, 60)
    if (!raw) throw new RuntimeException("Empty /device/fullJson/${deviceId} response.")
    def parsed = new JsonSlurper().parseText(raw)
    if (!(parsed instanceof Map)) throw new RuntimeException("/device/fullJson/${deviceId} did not return a JSON object.")
    return parsed
}

def extractDeviceNode(Map full) {
    if (!full) return [:]
    def d = full.device
    if (d instanceof Map) return d
    return full
}

def detectCurrentDriverSpec(device) {
    if (!device) return null
    return detectCurrentDriverSpecById(device.id?.toString(), device)
}

def detectCurrentDriverSpecById(String deviceId, deviceFallback = null) {
    if (!deviceId) return null

    try {
        def full = getDeviceFullJsonMap(deviceId)
        def d = extractDeviceNode(full)
        def id = pickValue(full, d, ["deviceTypeId", "typeId", "driverTypeId"], null)
        def readable = pickValue(full, d, ["deviceTypeReadableType", "typeReadableType", "readableType"], null)
        def name = pickValue(full, d, ["deviceTypeName", "typeName", "driverName", "driver", "type", "deviceType.name", "deviceType"], null)
        if (!name) name = findCurrentDriverFromEditHtmlSafeById(deviceId)
        if (id || name) {
            return normalizeDriverSpec([id: id, readableType: readable, name: name, source: "fullJson"])
        }
    } catch (Exception e) {
        if (enableDebugLogging || logDriverCatalogDebug) log.debug "detectCurrentDriverSpecById failed for ${deviceId}: ${e.message}"
    }

    def fallbackName = deviceFallback ? detectCurrentDriverName(deviceFallback) : findCurrentDriverFromEditHtmlSafeById(deviceId)
    return fallbackName ? [id: null, readableType: null, name: fallbackName, source: "fallback"] : null
}

def verifyCurrentDriverSpec(String deviceId, Map expectedSpec, String phaseLabel) {
    def expected = normalizeDriverSpec(expectedSpec ?: [:])
    if (!expected?.id) throw new RuntimeException("No expected deviceTypeId is available for ${phaseLabel}.")

    def actual = detectCurrentDriverSpecById(deviceId)
    if (!actual?.id) throw new RuntimeException("Could not read the actual deviceTypeId for ${phaseLabel}.")

    if (actual.id.toString() != expected.id.toString()) {
        throw new RuntimeException("Type verification failed for ${phaseLabel}: expected id=${expected.id} (${expected.name ?: '?'}/${expected.readableType ?: '?'}), actual id=${actual.id} (${actual.name ?: '?'}/${actual.readableType ?: '?'}).")
    }
    if (expected.readableType && actual.readableType && !actual.readableType.equalsIgnoreCase(expected.readableType)) {
        throw new RuntimeException("Readable-Type verification failed for ${phaseLabel}: expected ${expected.readableType}, actual ${actual.readableType}.")
    }

    log.info "Verified ${phaseLabel} for device ${deviceId}: id=${actual.id}, readableType=${actual.readableType}, name='${actual.name}'"
    return actual
}

def detectCurrentDriverName(device) {
    if (!device) return null
    for (String propertyName in ["typeName", "deviceTypeName"]) {
        try {
            def value = device."${propertyName}"
            if (value?.toString()?.trim()) return value.toString().trim()
        } catch (Exception ignored) {
        }
    }
    try {
        def value = device.getTypeName()
        if (value?.toString()?.trim()) return value.toString().trim()
    } catch (Exception ignored) {
    }
    return findCurrentDriverFromEditHtmlSafeById(device.id?.toString())
}

def findCurrentDriverFromEditHtmlSafe(device) {
    return findCurrentDriverFromEditHtmlSafeById(device?.id?.toString())
}

def findCurrentDriverFromEditHtmlSafeById(String deviceId) {
    if (!deviceId) return null
    try {
        def html = hubInternalGet("/device/edit/${deviceId}", null, 30)
        return findCurrentDriverFromEditHtml(html)
    } catch (Exception ignored) {
        return null
    }
}

def fetchDeviceDetailHtml(String deviceId, String reason = "driver change", boolean logSuccess = false) {
    if (!deviceId) return ""
    try {
        def html = hubInternalGet("/device/edit/${deviceId}", ["_": now().toString()], 60)
        if (!html) throw new RuntimeException("empty response")
        if (logSuccess || enableDebugLogging) {
            log.info "Fetched Device Detail HTML for device ${deviceId} after ${reason}; response length=${html.size()}."
        }
        return html
    } catch (Exception e) {
        log.warn "Could not fetch Device Detail HTML for device ${deviceId} after ${reason}: ${e.message}"
        return ""
    }
}

def readRelevantDeviceDataFresh(String deviceId) {
    def out = summarizeRelevantDeviceData(deviceId, true) ?: [:]
    def html = fetchDeviceDetailHtml(deviceId, "Get Info verification poll", false)
    if (html) collectRelevantDeviceDataFromHtml(html, out)
    return out
}

def collectRelevantDeviceDataFromHtml(String html, Map out) {
    if (!html || out == null) return

    // Capture JSON-like key/value pairs that may be embedded in the Device Detail page.
    def jsonMatcher = (html =~ /(?is)["'](application|endpointId|profileId|firmwareMT|manufacturer|model|softwareBuild|softwareBuildId|inClusters|outClusters)["']\s*:\s*["']([^"']*)["']/)
    while (jsonMatcher.find()) {
        def key = canonicalRelevantDeviceDataKey(jsonMatcher.group(1))
        def value = htmlUnescape(jsonMatcher.group(2)?.toString() ?: "").trim()
        if (key && value) out[key] = value
    }

    // Capture simple table-like label/value rows from older Device Detail renderings.
    def rowMatcher = (html =~ /(?is)>\s*(Application|Endpoint Id|Profile Id|Firmware MT|Manufacturer|Model|Software Build|In Clusters|Out Clusters)\s*<[^>]*>.*?<[^>]+>\s*([^<]{1,500})\s*</)
    while (rowMatcher.find()) {
        def key = canonicalRelevantDeviceDataKey(rowMatcher.group(1))
        def value = htmlUnescape(stripTags(rowMatcher.group(2)?.toString() ?: "")).trim()
        if (key && value) out[key] = value
    }
}

def canonicalRelevantDeviceDataKey(String key) {
    def n = key?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") ?: ""
    def aliases = [
        application: "application",
        endpointid: "endpointId",
        profileid: "profileId",
        firmwaremt: "firmwareMT",
        manufacturer: "manufacturer",
        model: "model",
        softwarebuild: "softwareBuild",
        softwarebuildid: "softwareBuild",
        inclusters: "inClusters",
        outclusters: "outClusters"
    ]
    return aliases[n]
}

def normalizeRelevantDeviceData(Map data) {
    def out = [:]
    (data ?: [:]).each { k, v ->
        def key = canonicalRelevantDeviceDataKey(k?.toString())
        if (key && v != null && v.toString().trim() != "") out[key] = v.toString().trim()
    }
    return out
}

def relevantDeviceDataChanged(Map before, Map after) {
    return normalizeRelevantDeviceData(before ?: [:]) != normalizeRelevantDeviceData(after ?: [:])
}

def findCurrentDriverFromEditHtml(String html) {
    if (!html) return null
    def selectMatcher = (html =~ /(?is)<select\b[^>]*(?:name|id)=["'][^"']*(?:deviceType|type)[^"']*["'][^>]*>.*?<\/select>/)
    while (selectMatcher.find()) {
        def selected = findSelectedOption(selectMatcher.group(0), true)
        if (selected?.text) return selected.text
    }
    return null
}

def findDriverTypeByName(String targetName, String preferredReadableType = null) {
    def target = targetName?.trim()
    if (!target) return null

    def targetNorm = normalizeDriverText(target)
    def catalog = getDriverCatalog()
    if (logDriverCatalogDebug || enableDebugLogging) {
        log.debug "Driver catalog contains ${catalog.size()} candidates. Looking for '${target}'."
    }

    def exact = catalog.findAll { normalizeDriverText(it.name) == targetNorm }
    def contains = catalog.findAll { normalizeDriverText(it.name)?.contains(targetNorm) }
    def candidates = exact ?: contains
    if (!candidates) return null

    candidates = candidates.collect { normalizeDriverSpec(it as Map) }.findAll { it.id }
    if (!candidates) return null

    if (preferredReadableType) {
        def pref = candidates.findAll { (it.readableType ?: "").equalsIgnoreCase(preferredReadableType) }
        if (pref) candidates = pref
    }

    // For the temporary generic driver, prefer the built-in/System Device driver
    // over any custom driver whose name happens to contain Device.
    if (targetNorm == "device") {
        def systemExact = candidates.findAll { (it.readableType ?: "").equalsIgnoreCase("System") && normalizeDriverText(it.name) == targetNorm }
        if (systemExact) candidates = systemExact
    }

    def chosen = candidates[0]
    if (logDriverCatalogDebug || enableDebugLogging) {
        log.debug "Matched driver '${target}' to id=${chosen.id}, readableType=${chosen.readableType}, name='${chosen.name}', source=${chosen.source}. Candidates=${candidates.collect { it.name + ':' + it.id + ':' + it.readableType }.take(10)}"
    }
    return chosen
}

def getDriverCatalog() {
    def catalog = []

    [
        [path: "/device/drivers", readableType: "System"],
        [path: "/hub2/userDeviceTypes", readableType: "User"]
    ].each { ep ->
        try {
            def raw = hubInternalGet(ep.path, null, 60)
            catalog.addAll(parseDriverCatalog(raw, ep.readableType, ep.path))
        } catch (Exception e) {
            if (enableDebugLogging || logDriverCatalogDebug) log.warn "Could not read driver catalog ${ep.path}: ${e.message}"
        }
    }

    // Dedupe by readableType/id/name.
    def seen = [] as Set
    def out = []
    catalog.each { c ->
        def n = normalizeDriverSpec(c as Map)
        if (n.id && n.name) {
            def key = "${n.readableType}|${n.id}|${normalizeDriverText(n.name)}"
            if (!seen.contains(key)) {
                seen << key
                out << n
            }
        }
    }
    return out
}

def parseDriverCatalog(String raw, String defaultReadableType, String source) {
    def catalog = []
    if (!raw) return catalog

    try {
        def parsed = new JsonSlurper().parseText(raw)
        collectDriverCandidatesFromJson(parsed, defaultReadableType, source, catalog)
    } catch (Exception ignored) {
        // Some endpoints/firmware builds may return HTML or another format.
    }

    // Also parse any <option value='id'>Name</option> fragments if present.
    def optionMatcher = (raw =~ /(?is)<option\b[^>]*>.*?<\/option>/)
    while (optionMatcher.find()) {
        def optionHtml = optionMatcher.group(0)
        def value = getAttr(optionHtml, "value")
        def text = htmlUnescape(stripTags(optionHtml)).trim()
        if (value && text) {
            catalog << [id: value, name: text, readableType: defaultReadableType, source: source]
        }
    }

    return catalog
}

def collectDriverCandidatesFromJson(obj, String defaultReadableType, String source, List out) {
    if (obj instanceof Map) {
        def id = firstNonBlankFromMap(obj, ["deviceTypeId", "driverTypeId", "typeId", "id", "value"])
        def name = firstNonBlankFromMap(obj, ["deviceTypeName", "typeName", "driverName", "displayName", "name", "label", "title", "text"])
        def readable = firstNonBlankFromMap(obj, ["deviceTypeReadableType", "typeReadableType", "readableType"])
        if (id != null && name != null) {
            out << [id: id.toString(), name: name.toString(), readableType: (readable ?: defaultReadableType).toString(), source: source]
        }
        obj.values().each { collectDriverCandidatesFromJson(it, defaultReadableType, source, out) }
    } else if (obj instanceof Collection) {
        obj.each { collectDriverCandidatesFromJson(it, defaultReadableType, source, out) }
    }
}

def firstNonBlankFromMap(Map m, List keys) {
    for (String k in keys) {
        if (m.containsKey(k)) {
            def v = m[k]
            if (v != null && !(v instanceof String && v.trim() == "")) return v
        }
    }
    return null
}

def driverCatalogSummaryForLog(String target) {
    try {
        def targetNorm = normalizeDriverText(target)
        def catalog = getDriverCatalog()
        def matches = catalog.findAll { normalizeDriverText(it.name)?.contains(targetNorm) }
        def sample = (matches ?: catalog).collect { "${it.name} [id=${it.id}, type=${it.readableType}, source=${it.source}]" }.take(12).join("; ")
        return sample ? "Catalog sample: ${sample}" : "Driver catalog was empty."
    } catch (Exception e) {
        return "Could not build driver catalog summary: ${e.message}"
    }
}

def pickValue(Map full, Map d, List paths, Object fallback = null) {
    for (String p in paths) {
        def v = getPathValue(d, p)
        if (isPresentValue(v)) return v
        v = getPathValue(full, p)
        if (isPresentValue(v)) return v
    }
    return fallback
}

def getPathValue(obj, String path) {
    if (!(obj instanceof Map) || !path) return null
    def cur = obj
    for (String part in path.tokenize('.')) {
        if (!(cur instanceof Map)) return null
        if (!cur.containsKey(part)) return null
        cur = cur[part]
    }
    return cur
}

def isPresentValue(v) {
    return v != null && !(v instanceof String && v.trim() == "")
}

def formValue(v) {
    if (v == null) return ""
    if (v instanceof Boolean) return v ? "true" : "false"
    if (v instanceof Collection) return v.collect { formValue(it) }.findAll { it != null }.join(',')
    if (v instanceof Map) {
        if (v.id != null) return v.id.toString()
        if (v.name != null) return v.name.toString()
        return jsonOutputCompat(v)
    }
    return v.toString()
}

def checkboxValue(v) {
    if (v == null) return "false"
    def s = v.toString().trim().toLowerCase()
    if (s in ["true", "on", "yes", "1"]) return "on"
    return "false"
}

def jsonOutputCompat(v) {
    // Avoid importing groovy.json.JsonOutput just to stringify rare nested values.
    return v?.toString() ?: ""
}

// The following helpers are still used for best-effort current-driver name
// detection on firmware that exposes a plain HTML Type dropdown. They are not
// used for posting driver changes in v1.03.

def findOptionInSelect(String selectHtml, String desiredText) {
    def optionMatcher = (selectHtml =~ /(?is)<option\b[^>]*>.*?<\/option>/)
    def desiredNorm = normalizeDriverText(desiredText)

    def best = null
    while (optionMatcher.find()) {
        def optionHtml = optionMatcher.group(0)
        def value = getAttr(optionHtml, "value")
        def text = htmlUnescape(stripTags(optionHtml)).trim()
        def textNorm = normalizeDriverText(text)

        if (textNorm == desiredNorm) {
            return [value: value ?: text, text: text]
        }

        if (!best && textNorm?.contains(desiredNorm)) {
            best = [value: value ?: text, text: text]
        }
    }

    return best
}

def surroundingFormHtml(String html, int selectStart, int selectEnd) {
    int formStart = html.lastIndexOf("<form", selectStart)
    int formEnd = html.indexOf("</form>", selectEnd)
    if (formStart >= 0 && formEnd > formStart) {
        return html.substring(formStart, formEnd + 7)
    }
    return null
}

def parseNamedInputs(String formHtml) {
    def fields = [:]

    def inputMatcher = (formHtml =~ /(?is)<input\b[^>]*>/)
    while (inputMatcher.find()) {
        def tag = inputMatcher.group(0)
        def name = getAttr(tag, "name")
        if (!name) continue

        def type = (getAttr(tag, "type") ?: "").toLowerCase()
        if ((type == "checkbox" || type == "radio") && !(tag ==~ /(?is).*?\bchecked\b.*?/)) {
            continue
        }

        fields[name] = getAttr(tag, "value") ?: ""
    }

    def textareaMatcher = (formHtml =~ /(?is)<textarea\b[^>]*>.*?<\/textarea>/)
    while (textareaMatcher.find()) {
        def tag = textareaMatcher.group(0)
        def name = getAttr(tag, "name")
        if (!name) continue
        fields[name] = htmlUnescape(stripTags(tag))
    }

    def selectMatcher = (formHtml =~ /(?is)<select\b[^>]*>.*?<\/select>/)
    while (selectMatcher.find()) {
        def selectHtml = selectMatcher.group(0)
        def name = getAttr(selectHtml, "name")
        if (!name) continue
        def selected = findSelectedOption(selectHtml)
        if (selected != null) fields[name] = selected
    }

    return fields
}

// -----------------------------------------------------------------------------
// Device commands
// -----------------------------------------------------------------------------

def buildCleanupCommandQueue(Map q) {
    // Optional deletions (all default OFF since v1.19), then Get Info. Get Info must stay last: it
    // repopulates fingerprint Device Data, and the strict-mode retry re-runs only the final command.
    def queue = []
    def options = q?.cleanupOptions ?: [:]
    if (options.scheduledJobs == true) queue << [cmd: "deleteAllScheduledJobs", args: [], argTypes: [], display: "deleteAllScheduledJobs"]
    if (options.childDevices == true) queue << [cmd: "deleteAllChildDevices", args: [], argTypes: [], display: "deleteAllChildDevices"]
    if (options.currentStates == true) queue << [cmd: "deleteAllCurrentStates", args: [], argTypes: [], display: "deleteAllCurrentStates"]
    if (options.stateVariables == true) queue << [cmd: "deleteAllStates", args: [], argTypes: [], display: "deleteAllStates"]
    queue << [
        cmd: "getInfo",
        args: [],
        argTypes: [],
        display: "getInfo",
        postDelaySeconds: safeInt(q?.getInfoPollSeconds, 2, 1, 15)
    ]
    return queue
}

def buildPostRestoreCommandQueue(Map q) {
    def queue = []
    def options = q?.postOptions ?: [:]

    // initialize() clears/rebuilds driver state, so it must precede configure(All).
    if (options.initialize != false) queue << [cmd: "initialize", args: [], argTypes: [], display: "initialize"]
    if (options.configureAll != false) queue << [cmd: "configure", args: ["All"], argTypes: ["ENUM"], display: "configure(All)"]
    if (options.configureNoArg == true) queue << [cmd: "configure", args: [], argTypes: [], display: "configure"]
    if (options.refreshAll != false) queue << [cmd: "refresh", args: ["All"], argTypes: ["ENUM"], display: "refresh(All)"]
    if (options.refresh != false) queue << [cmd: "refresh", args: [], argTypes: [], display: "refresh"]
    return queue
}

def submitDeviceCommandAsync(String deviceId, Map spec, String phase, int commandIndex) {
    if (!deviceId) throw new RuntimeException("No device ID supplied.")
    def cmd = spec?.cmd?.toString()?.trim()
    if (!cmd) throw new RuntimeException("No command name supplied.")

    def args = (spec?.args ?: []) as List
    def argTypes = (spec?.argTypes ?: []) as List

    def q = state.driverExchange ?: [:]
    if (!q.running) throw new RuntimeException("Queue is no longer running.")
    if (currentPendingDeviceCommand()) throw new RuntimeException("Another device command is already awaiting a callback.")

    def token = "${now()}-${deviceId}-${phase}-${commandIndex}"
    def pending = [
        token: token,
        deviceId: deviceId.toString(),
        phase: phase,
        index: commandIndex,
        display: spec?.display?.toString() ?: cmd,
        cmd: cmd,
        kind: spec?.kind?.toString(),
        postDelaySeconds: safeInt(spec?.postDelaySeconds, 0, 0, 60),
        submittedAt: nowFormatted(),
        submittedAtMs: now()
    ]

    // Confirmed transport: this mirrors Hubitat's Device Detail request and the
    // successful isolated device-8 test. There is no query string. The command is
    // carried in an application/json body containing id, method, and args.
    def jsonDeviceId
    try {
        jsonDeviceId = deviceId.toLong()
    } catch (Exception ignored) {
        jsonDeviceId = deviceId.toString()
    }
    // Hubitat's Device Detail page wraps typed arguments as objects, for example:
    //   {"type":"ENUM","value":"All"}
    // Untyped arguments remain plain values for compatibility with commands that do not expose
    // a Hubitat argument type. No-argument commands continue to send an empty args array.
    def jsonArgs = []
    args.eachWithIndex { value, int i ->
        def argType = i < argTypes.size() ? argTypes[i]?.toString()?.trim() : null
        if (argType) {
            jsonArgs << [type: argType, value: value]
        } else {
            jsonArgs << value
        }
    }

    Map jsonBody = [
        id: jsonDeviceId,
        method: cmd,
        args: jsonArgs
    ]

    def commandBase = q.commandBaseUrl?.toString()?.trim() ?: "http://127.0.0.1:8080"
    def commandPath = normalizePath(q.commandPath ?: deviceCommandPath ?: "/device/runmethod")
    def commandUri = "${commandBase}${commandPath}"
    def jsonBodyText = JsonOutput.toJson(jsonBody)

    def headers = [
        "Accept": "*/*",
        "Connection": "keep-alive",
        "X-Requested-With": "XMLHttpRequest",
        "Referer": "${commandBase}/device/edit/${urlEncodeComponent(deviceId)}",
        "Origin": commandBase
    ]
    def cookie = getHubSecurityCookie()
    if (cookie) headers["Cookie"] = cookie

    def params = [
        uri: commandUri,
        requestContentType: "application/json",
        contentType: "application/json",
        textParser: true,
        headers: headers,
        body: jsonBody
    ]

    pending.uri = commandUri
    pending.requestBody = jsonBodyText
    // atomicState is committed independently of the current app execution. This prevents the
    // local 127.0.0.1 callback from arriving before a regular state write becomes visible.
    storePendingDeviceCommand(pending)
    scheduleDriverExchangeWatchdog()

    if (enableDebugLogging) {
        log.debug "Submitting async JSON device command ${pending.display} to device ${deviceId} via ${commandUri}; body=${jsonBodyText}; token=${token}"
    }

    unschedule("deviceCommandTimeout")
    runIn(60, "deviceCommandTimeout")
    try {
        asynchttpPost("deviceCommandCallback", params, pending)
    } catch (Exception e) {
        unschedule("deviceCommandTimeout")
        clearPendingDeviceCommand(token)
        throw e
    }
}

def deviceCommandCallback(response, data) {
    def pending = data instanceof Map ? data : [:]
    def q = state.driverExchange ?: [:]

    if (!q.running) {
        if (enableDebugLogging) log.debug "Ignoring async device-command callback because the queue is no longer running."
        return
    }
    def registered = currentPendingDeviceCommand()
    boolean exactMatch = pending?.token && registered?.token?.toString() == pending.token.toString()
    boolean earlyMatch = pending?.token && !registered &&
        q.currentDeviceId?.toString() == pending.deviceId?.toString() &&
        q.activeCommandPhase?.toString() == pending.phase?.toString() &&
        safeInt(q.activeCommandIndex, 0, 0, 999) == safeInt(pending.index, -1, -1, 999)
    if (!exactMatch && !earlyMatch) {
        log.warn "Ignoring stale or unmatched device-command callback. Returned token=${pending?.token}; atomic pending token=${registered?.token}; phase/index=${q.activeCommandPhase}/${q.activeCommandIndex}."
        return
    }
    if (earlyMatch) {
        log.warn "Recovered a fast device-command callback that arrived before the atomic pending token was visible: ${pending.display} on device ${pending.deviceId}."
    }

    clearPendingDeviceCommand(pending.token?.toString())
    unschedule("deviceCommandTimeout")

    Integer status = null
    boolean hasError = false
    String responseText = ""
    String errorText = ""
    try { status = response?.getStatus()?.toString()?.toInteger() } catch (Exception ignored) {
        try { status = response?.status?.toString()?.toInteger() } catch (Exception ignored2) { }
    }
    try { hasError = response?.hasError() == true } catch (Exception ignored) { }
    try { responseText = response?.getData()?.toString() ?: "" } catch (Exception ignored) { }
    if (hasError || status == null || status < 200 || status >= 300) {
        try { errorText = response?.getErrorMessage()?.toString() ?: "" } catch (Exception ignored) { }
        if (!errorText) {
            try { errorText = response?.getErrorData()?.toString() ?: "" } catch (Exception ignored) { }
        }
        if (!errorText) errorText = responseText
        if (!errorText) errorText = "HTTP ${status != null ? status : 'unknown'}"
    }

    def responseLower = responseText.toLowerCase()
    def commandErrorMarkers = ["missingmethodexception", "no signature of method", "command not found", "unknown command", "not a supported command", "server error"]
    def marker = commandErrorMarkers.find { responseLower.contains(it) }

    Boolean hubSuccess = null
    String hubMessage = null
    if (responseText?.trim()?.startsWith("{")) {
        try {
            def parsed = new JsonSlurper().parseText(responseText)
            if (parsed instanceof Map && parsed.containsKey("success")) hubSuccess = parsed.success == true
            if (parsed instanceof Map && parsed.message != null) hubMessage = parsed.message.toString()
        } catch (Exception ignored) { }
    }

    boolean success = !hasError && status != null && status >= 200 && status < 300 && !marker && hubSuccess != false
    if (marker) errorText = "Hub response indicates command failure (${marker}): ${responseText.take(240)}"
    if (hubSuccess == false) errorText = hubMessage ?: "Hub returned success=false: ${responseText.take(240)}"

    if (enableDebugLogging) {
        log.debug "Async device-command callback token=${pending.token}; status=${status}; hasError=${hasError}; success=${success}; response=${responseText.take(160)}"
    }
    recordAsyncCommandResult(success, pending, errorText, status)
}

def deviceCommandTimeout() {
    def q = state.driverExchange ?: [:]
    def pending = currentPendingDeviceCommand()
    if (!q.running || !pending) return
    log.warn "Async device command timed out waiting for callback: ${pending.display} on device ${pending.deviceId}; token=${pending.token}"
    recordAsyncCommandResult(false, pending, "No asynchronous JSON /device/runmethod callback was received within 60 seconds.", null)
}

def recordAsyncCommandResult(boolean success, Map pending, String errorText = null, Integer status = null) {
    def q = state.driverExchange ?: [:]
    if (!q.running) return

    def id = pending?.deviceId?.toString() ?: q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: async command result has no device ID.")
        return
    }

    def processedTokens = (q.processedCommandTokens ?: []) as List
    if (pending?.token && processedTokens.contains(pending.token.toString())) {
        if (enableDebugLogging) log.debug "Ignoring duplicate result for already processed async token=${pending.token}."
        return
    }
    int expectedIndex = safeInt(q.activeCommandIndex, 0, 0, 999)
    int returnedIndex = safeInt(pending?.index, expectedIndex, 0, 999)
    if (q.currentDeviceId?.toString() != id ||
        q.activeCommandPhase?.toString() != pending?.phase?.toString() ||
        returnedIndex != expectedIndex) {
        log.warn "Ignoring obsolete async result token=${pending?.token}; returned device/phase/index=${id}/${pending?.phase}/${returnedIndex}, current=${q.currentDeviceId}/${q.activeCommandPhase}/${expectedIndex}."
        return
    }

    clearPendingDeviceCommand(pending?.token?.toString())
    q.pendingCommand = null
    int idx = returnedIndex
    def result = getResult(q, id)
    def display = pending?.display?.toString() ?: pending?.cmd?.toString() ?: "command"
    def phase = pending?.phase?.toString() ?: q.activeCommandPhase?.toString()

    if (phase == "firmware") {
        q.activeCommandIndex = idx + 1
        if (pending?.token) {
            processedTokens << pending.token.toString()
            q.processedCommandTokens = processedTokens.takeRight(20)
        }
        if (success) log.info "Executed ${display} on device ${id} via ASYNC JSON LOOPBACK${status != null ? ' (HTTP ' + status + ')' : ''}"
        q = markExchangeProgress(q, "Completed ${display} on device ${id}")
        handleFirmwareCommandResult(q, result, pending, success, errorText ?: "Unknown asynchronous command failure.")
        return
    }

    if (success) {
        if (phase == "cleanup") {
            result.cleanupCommands = result.cleanupCommands ?: []
            result.cleanupCommands << display
        } else {
            result.postRestoreCommands = result.postRestoreCommands ?: []
            result.postRestoreCommands << display
        }
        log.info "Executed ${display} on device ${id} via ASYNC JSON LOOPBACK${status != null ? ' (HTTP ' + status + ')' : ''}"
    } else {
        def msg = errorText ?: "Unknown asynchronous command failure."
        if (phase == "cleanup") {
            result.cleanupErrors = result.cleanupErrors ?: []
            result.cleanupErrors << [command: display, error: msg]
            result.warnings = (result.warnings ?: []) + ["Cleanup/Get Info warning: ${display}: ${msg}"]
            log.warn "Cleanup/Get Info command failed for ${result.name} [${id}]: ${display}: ${msg}"
        } else {
            result.postRestoreErrors = result.postRestoreErrors ?: []
            result.postRestoreErrors << [command: display, error: msg]
            result.warnings = (result.warnings ?: []) + ["Post-restore warning: ${display}: ${msg}"]
            log.warn "Post-restore command failed for ${result.name} [${id}]: ${display}: ${msg}"
        }
    }

    q.activeCommandIndex = idx + 1
    if (pending?.token) {
        processedTokens << pending.token.toString()
        q.processedCommandTokens = processedTokens.takeRight(20)
    }
    q = markExchangeProgress(q, "Completed ${display} on device ${id}")
    q.results[id] = result
    state.driverExchange = q

    if (phase == "cleanup") {
        int delaySeconds = safeInt(q.cleanupCommandSpacingSeconds, 1, 1, 30)
        if (success && pending?.cmd?.toString() == "getInfo") {
            fetchDeviceDetailHtml(id, "Get Info command", true)
            q.fingerprintGetInfoAttempts = safeInt(q.fingerprintGetInfoAttempts, 0, 0, 5) + 1
            q.fingerprintVerifyStartedAt = now()
            delaySeconds = safeInt(pending?.postDelaySeconds, safeInt(q.getInfoPollSeconds, 2, 1, 15), 1, 15)
            q.message = "Get Info attempt ${q.fingerprintGetInfoAttempts}/${safeInt(q.getInfoMaxAttempts, 2, 1, 5)} was accepted. Polling fresh Device Data while the temporary Device driver remains active."
            result.message = q.message
            q.results[id] = result
            state.driverExchange = q
            log.info q.message
        } else if (success && safeInt(pending?.postDelaySeconds, 0, 0, 60) > 0) {
            delaySeconds = safeInt(pending.postDelaySeconds, 5, 1, 60)
        } else {
            result.message = "${success ? 'Executed' : 'Finished with warning'} ${display}; waiting ${delaySeconds}s before the next Get Info step."
            q.results[id] = result
            state.driverExchange = q
        }
        scheduleExchangeStep(q, delaySeconds, "driverExchangeCleanupCommandStep", "continue cleanup queue after ${display}")
    } else {
        int delaySeconds = safeInt(q.postCommandSpacingSeconds, 5, 1, 60)
        result.message = "${success ? 'Executed' : 'Finished with warning'} ${display}; waiting ${delaySeconds}s before the next post-restore step."
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, delaySeconds, "driverExchangePostCommandStep", "continue post-restore queue after ${display}")
    }
}

def assertSuccessfulInternalResponse(resp, String actionLabel, boolean allowRedirect = true) {
    if (resp == null) throw new RuntimeException("${actionLabel} returned no HTTP response.")
    Integer status = null
    try { status = resp.status?.toString()?.toInteger() } catch (Exception ignored) { }
    if (status == null) throw new RuntimeException("${actionLabel} returned no HTTP status.")
    int upperExclusive = allowRedirect ? 400 : 300
    if (status < 200 || status >= upperExclusive) {
        throw new RuntimeException("${actionLabel} returned HTTP ${status}: ${resp.data?.toString()?.take(240)}")
    }
}

// -----------------------------------------------------------------------------
// -----------------------------------------------------------------------------
// JSON device-command transport is implemented above with asynchttpPost() callbacks.
// -----------------------------------------------------------------------------

// Internal HTTP helpers
// -----------------------------------------------------------------------------

def getHubSecurityCookie() {
    if (hubSecurityEnabled != true) return null

    if (!hubSecurityUser || !hubSecurityPassword) {
        throw new RuntimeException("Hub Security is enabled but username/password are not configured.")
    }

    if (state.hubSecurityCookie && state.hubSecurityCookieExpiry && state.hubSecurityCookieExpiry > now()) {
        return state.hubSecurityCookie
    }

    def cookie = null
    httpPost([
        uri: "http://127.0.0.1:8080",
        path: "/login",
        body: [username: hubSecurityUser, password: hubSecurityPassword],
        textParser: true,
        ignoreSSLIssues: true,
        timeout: 30
    ]) { resp ->
        cookie = resp?.headers?.'Set-Cookie'?.toString()?.split(";")?.getAt(0)
    }

    if (!cookie) throw new RuntimeException("Hub Security login returned no cookie.")

    state.hubSecurityCookie = cookie
    state.hubSecurityCookieExpiry = now() + (30 * 60 * 1000)
    return cookie
}

private boolean shouldRetryWithFreshCookie(Exception e, boolean isRetry) {
    if (!isRetry && hubSecurityEnabled == true && (e.message?.contains("401") || e.message?.contains("403") || e.message?.contains("Unauthorized"))) {
        state.remove("hubSecurityCookie")
        state.remove("hubSecurityCookieExpiry")
        return true
    }
    return false
}

def hubInternalGet(String path, Map query = null, int timeout = 30, boolean isRetry = false) {
    def cookie = getHubSecurityCookie()
    def params = [
        uri: "http://127.0.0.1:8080",
        path: normalizePath(path),
        textParser: true,
        ignoreSSLIssues: true,
        timeout: timeout
    ]
    if (query) params.query = query
    params.headers = ["Cache-Control": "no-cache, no-store, must-revalidate", "Pragma": "no-cache"]
    if (cookie) params.headers["Cookie"] = cookie

    def responseText = null
    try {
        httpGet(params) { resp ->
            try {
                responseText = resp.data.text
            } catch (Exception readErr) {
                responseText = resp.data?.toString()
            }
        }
    } catch (Exception e) {
        if (shouldRetryWithFreshCookie(e, isRetry)) return hubInternalGet(path, query, timeout, true)
        throw e
    }

    return responseText
}

def hubInternalPostForm(String path, Map body, int timeout = 60, boolean isRetry = false) {
    def cookie = getHubSecurityCookie()
    def params = [
        uri: "http://127.0.0.1:8080",
        path: normalizePath(path),
        requestContentType: "application/x-www-form-urlencoded",
        textParser: true,
        headers: ["Connection": "keep-alive"],
        body: body,
        timeout: timeout,
        ignoreSSLIssues: true
    ]
    if (cookie) params.headers["Cookie"] = cookie

    def result = null
    try {
        httpPost(params) { resp ->
            def responseData = resp.data
            try {
                responseData = responseData.text
            } catch (Exception readErr) {
                responseData = responseData?.toString()
            }
            result = [
                status: resp.status,
                location: resp.headers?.'Location'?.toString(),
                data: responseData
            ]
        }
    } catch (Exception e) {
        if (shouldRetryWithFreshCookie(e, isRetry)) return hubInternalPostForm(path, body, timeout, true)
        throw e
    }

    return result
}

// -----------------------------------------------------------------------------
// Best-effort Device Data summary
// -----------------------------------------------------------------------------

def summarizeRelevantDeviceData(String deviceId, boolean bypassCache = false) {
    try {
        def full = getDeviceFullJsonMap(deviceId, bypassCache)
        def out = [:]
        collectRelevantDeviceData(full, out)
        return out
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Could not summarize Device Data for ${deviceId}: ${e.message}"
        return [:]
    }
}

def collectRelevantDeviceData(obj, Map out) {
    if (obj instanceof Map) {
        def nameValue = obj.name ?: obj.key ?: obj.dataName
        if (nameValue && obj.containsKey("value") && isScalarValue(obj.value) && isRelevantDeviceDataKey(nameValue.toString())) {
            out[nameValue.toString()] = obj.value?.toString()
        }
        obj.each { k, v ->
            if (isScalarValue(v) && isRelevantDeviceDataKey(k?.toString())) {
                out[k.toString()] = v?.toString()
            } else if (v instanceof Map || v instanceof Collection) {
                collectRelevantDeviceData(v, out)
            }
        }
    } else if (obj instanceof Collection) {
        obj.each { collectRelevantDeviceData(it, out) }
    }
}

// -----------------------------------------------------------------------------
// Firmware signature helpers
// -----------------------------------------------------------------------------
//
// Sources, by trust:
//   fwVersion / fwDate     Inovelli driver state, written when the switch answers a Basic-cluster read
//                          (SW Build ID 0x4000 / date code 0x0006). Reflects the running image, but only
//                          refreshes when refresh() runs. Device-confirmed.
//   softwareBuild          Hubitat Device Data. Updated by the platform around Get Info / OTA. Used as a
//                          fallback indicator only when fwVersion is not visible.
//   firmwareMT             Hubitat Device Data from the switch's OTA Query Next Image request. Shown for
//                          information only: the switch sends that request at the START of an OTA session
//                          with its old version, so it must not be read as a completion signal.

def canonicalFirmwareKey(String key) {
    def n = key?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") ?: ""
    def aliases = [
        fwversion: "fwVersion",
        firmwareversion: "firmwareVersion",
        fwdate: "fwDate",
        softwarebuild: "softwareBuild",
        softwarebuildid: "softwareBuild",
        firmwaremt: "firmwareMT"
    ]
    return aliases[n]
}

def readFirmwareSignature(String deviceId) {
    def out = [:]
    try {
        def full = getDeviceFullJsonMap(deviceId, true)
        collectFirmwareFields(full, out)
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Could not read firmware fields for ${deviceId}: ${e.message}"
    }
    return out
}

def collectFirmwareFields(obj, Map out) {
    if (obj instanceof Map) {
        // name/value pair entries, e.g. [name: "fwVersion", value: "3.04"]
        def nameValue = obj.name ?: obj.key ?: obj.dataName
        if (nameValue && obj.containsKey("value") && isScalarValue(obj.value)) {
            def key = canonicalFirmwareKey(nameValue.toString())
            def v = obj.value?.toString()?.trim()
            if (key && v && !out.containsKey(key)) out[key] = v
        }
        obj.each { k, v ->
            if (isScalarValue(v)) {
                def key = canonicalFirmwareKey(k?.toString())
                def s = v?.toString()?.trim()
                if (key && s && !out.containsKey(key)) out[key] = s
            } else if (v instanceof Map || v instanceof Collection) {
                collectFirmwareFields(v, out)
            }
        }
    } else if (obj instanceof Collection) {
        obj.each { collectFirmwareFields(it, out) }
    }
}

def firmwareField(Map sig, String key) {
    def v = sig?.get(key)
    def s = v?.toString()?.trim()
    return s ? s : null
}

def normalizeFirmwareValue(String v) {
    def s = v?.toString()?.trim()?.toLowerCase() ?: ""
    if (s.startsWith("0x")) s = s.substring(2)
    return s
}

def firmwareFieldChanged(Map before, Map after, String key) {
    def b = firmwareField(before, key)
    def a = firmwareField(after, key)
    return b != null && a != null && normalizeFirmwareValue(b) != normalizeFirmwareValue(a)
}

// Device-confirmed version keys visible in this signature.
def firmwareConfirmedKeys(Map sig) {
    return ["fwVersion", "firmwareVersion"].findAll { firmwareField(sig, it) != null }
}

// For the "already at target" skip: trust the device-confirmed version when visible, otherwise softwareBuild.
def firmwareSkipKeys(Map sig) {
    return firmwareConfirmedKeys(sig) ?: ["softwareBuild"]
}

def parseFirmwareTargets(value) {
    if (!value) return []
    return value.toString().split(",").collect { it.trim() }.findAll { it }
}

def firmwareMatchesTargets(Map sig, List keys, List targets) {
    if (!sig || !keys || !targets) return false
    def wanted = targets.collect { normalizeFirmwareValue(it?.toString()) }.findAll { it }
    return keys.any { k ->
        def v = firmwareField(sig, k)
        v != null && wanted.contains(normalizeFirmwareValue(v))
    }
}

def firmwareSummary(Map sig) {
    if (!sig) return "[no firmware fields visible]"
    def parts = ["fwVersion", "firmwareVersion", "fwDate", "softwareBuild", "firmwareMT"].findAll { firmwareField(sig, it) != null }.collect { "${it}=${firmwareField(sig, it)}" }
    return parts ? parts.join(", ") : "[no firmware fields visible]"
}

def isRelevantDeviceDataKey(String key) {
    def n = key?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") ?: ""
    return n in ["application", "endpointid", "profileid", "firmwaremt", "manufacturer", "model", "softwarebuild", "softwarebuildid", "inclusters", "outclusters"]
}

def relevantDeviceDataValue(Map data, String wantedKey) {
    if (!data || !wantedKey) return null
    def wanted = wantedKey.toLowerCase().replaceAll(/[^a-z0-9]/, "")
    def entry = data.find { k, v ->
        k?.toString()?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") == wanted
    }
    def value = entry?.value
    return value != null && value.toString().trim() != "" ? value : null
}

def isScalarValue(v) {
    return v == null || v instanceof CharSequence || v instanceof Number || v instanceof Boolean
}

// -----------------------------------------------------------------------------
// UI / rendering
// -----------------------------------------------------------------------------

// -----------------------------------------------------------------------------
// Live status (Hubitat server-side live update, firmware 2.3.7.114+)
// -----------------------------------------------------------------------------

def liveStatusEventName() {
    return "zdeuStatus${app.id}"
}

// Wraps the status block in an element Hubitat re-renders when the app's location event fires.
def liveStatusHtml(boolean compact) {
    def mode = (liveStatusMode ?: "device").toString()
    def inner = renderStatusHtml(compact)
    if (mode == "off") return inner
    def elementId = compact ? "zdeu-status-compact" : "zdeu-status-full"
    return "<div id='${elementId}' class='ssr-location-state-${liveStatusEventName()}'>${inner}</div>"
}

// Called by Hubitat for each element tagged ssr-location-state-<event> when that event fires.
String processServerSideRender(Map event) {
    boolean compact = event?.elementId?.toString()?.contains("compact") ?: false
    try {
        return renderStatusHtml(compact)
    } catch (Exception e) {
        log.warn "Live status render failed: ${e.message}"
        return "<p>Status temporarily unavailable; use Refresh Status Page.</p>"
    }
}

def publishLiveStatus(String reason, boolean stepLevel = false) {
    def mode = (liveStatusMode ?: "device").toString()
    if (mode == "off") return
    if (stepLevel && mode != "step") return
    try {
        sendLocationEvent(
            name: liveStatusEventName(),
            value: (reason ?: "update").take(200),
            descriptionText: "${app.label ?: app.name}: ${reason ?: 'status update'}",
            isStateChange: true
        )
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Live status event failed: ${e.message}"
    }
}

def renderReadinessHtml() {
    def devices = selectedDeviceList()
    def html = new StringBuilder()
    html << "<div style='border:1px solid #ddd;border-radius:6px;padding:10px;background:#fafafa;'>"
    html << "<div><b>Selected devices that will be frozen into the next queue:</b> ${devices?.size() ?: 0}</div>"
    if (devices) {
        html << "<ol style='margin:6px 0 8px 22px;padding:0;'>"
        devices.each { d ->
            def name = d?.displayName ?: d?.label ?: d?.name ?: d?.id
            html << "<li>${htmlEscape(name)} <span style='color:#666;'>[ID ${htmlEscape(d?.id)}]</span></li>"
        }
        html << "</ol>"
    }
    html << "<div><b>Mode:</b> ${dryRun ? 'Dry run' : 'LIVE MUTATION'}</div>"
    if (runFirmwareUpdateOpt != false) {
        def targets = parseFirmwareTargets(firmwareTargetVersions)
        def probeText = firmwareProbeOpt != false ? "refresh() probe every ${safeInt(firmwareProbeIntervalMinutes, 5)} min" : "no probing (usually waits the full maximum)"
        html << "<div><b>Firmware:</b> updateFirmware on the current driver, then wait up to ${safeInt(firmwareMaxWaitMinutes, 30)} min; ${htmlEscape(probeText)}; poll every ${safeInt(firmwarePollSeconds, 30)}s; ${safeInt(firmwarePostUpdateSettleSeconds, 90)}s settle after a new version is seen; targets: ${htmlEscape(targets ? targets.join(', ') + (skipWholeCycleAtTarget != false ? ' (devices already there skip the whole cycle)' : ' (devices already there skip only updateFirmware)') : 'none (no skipping)')}</div>"
        html << "<div><b>Worst-case run time:</b> about ${Math.round((((devices?.size() ?: 0) * (safeInt(firmwareMaxWaitMinutes, 30) + 3)) / 6.0) as double) / 10.0} h for ${devices?.size() ?: 0} device(s) if no update is ever detected early.</div>"
    } else {
        html << "<div><b>Firmware:</b> skipped</div>"
    }
    html << "<div><b>Temporary driver:</b> ${htmlEscape(genericDeviceDriverName ?: 'Device')}</div>"
    html << "<div><b>Restore:</b> ${htmlEscape((restoreMode ?: 'original') == 'original' ? 'Original detected driver per device' : (targetDriverName ?: ''))}</div>"
    def verifyModeText = [accepted: 'command accepted; warn if no visible data change', changed: 'require a Device Data change, or softwareBuild = switch-reported fwVersion', inClusters: 'require In Clusters'][(getInfoVerificationMode ?: 'accepted').toString()] ?: (getInfoVerificationMode ?: 'accepted')
    html << "<div><b>Temporary-driver step:</b> ${htmlEscape(readinessCleanupText())}Get Info; Device Detail HTML is fetched after Type changes and Get Info; verification=${htmlEscape(verifyModeText)}; poll every ${safeInt(getInfoPollSeconds, 2)}s for up to ${safeInt(getInfoSettleSeconds, 15)}s per attempt</div>"
    def post = []
    if (runInitializeOpt != false) post << 'initialize()'
    if (runConfigureOpt != false) post << 'configure(All)'
    if (runConfigureNoArgOpt == true) post << 'configure()'
    if (runRefreshAllOpt != false) post << 'refresh(All)'
    if (runRefreshOpt != false) post << 'refresh()'
    html << "<div><b>Post-restore:</b> ${htmlEscape(post ? post.join(' → ') : 'none')}</div>"
    html << "<div><b>Device-command transport:</b> Hubitat asynchronous JSON loopback (<code>POST http://127.0.0.1:8080/device/runmethod</code>; JSON body contains <code>id</code>, <code>method</code>, and <code>args</code>)</div>"
    html << "<div><b>Delay:</b> ${safeInt(saveSettleSeconds, 5)}s after each Type post; Get Info polling as shown above; ${safeInt(postCommandSpacingSeconds, 5)}s between post-restore commands; ${safeInt(deviceDataSettleSeconds, 20)}s final data settle; ${safeInt(betweenDeviceSeconds, 20)}s between devices</div>"
    html << "<div><b>Queue watchdog:</b> checks every 30s and attempts recovery after ${safeInt(watchdogStallSeconds, 90)}s without the expected continuation.</div>"
    html << "<div style='color:#8a4b00;margin-top:6px;'><b>Safety:</b> Get Info and post-restore commands are blocked unless the hub reports the expected deviceTypeId after each Type change.</div>"
    if (dryRun == false && confirmPhrase?.trim() != "EXCHANGE") {
        html << "<div style='color:#b00020;font-weight:bold;margin-top:6px;'>Type EXCHANGE in the confirmation box before starting a live run.</div>"
    }
    html << "</div>"
    return html.toString()
}

def renderStatusHtml(boolean compact = false) {
    def q = state.driverExchange
    if (!q) return "<p>No driver exchange queue has been run yet.</p>"

    def results = q.results ?: [:]
    def order = q.order ?: []
    int total = safeInt(q.total, order.size())
    int idx = safeInt(q.index, 0)
    int completed = results.values().count { (it.status ?: "") == "Completed" || (it.status ?: "") == "Dry run" }
    int failed = results.values().count { (it.status ?: "") == "Failed" }
    int warned = results.values().count { (it.warnings ?: []).size() > 0 }

    def statusText = q.running ? "Running" : (q.cancelled ? "Cancelled" : (q.completed ? "Completed" : "Stopped"))
    def color = q.running ? "#0b79d0" : (q.cancelled ? "#d08400" : (failed ? "#b00020" : "#2e7d32"))

    def html = new StringBuilder()
    html << """
        <div style='border:1px solid #ddd;border-radius:6px;padding:10px;background:#fafafa;'>
            <div><b>Status:</b> <span style='color:${color};font-weight:bold;'>${htmlEscape(statusText)}</span></div>
            <div><b>Mode:</b> ${q.dryRun ? 'Dry run' : 'Live mutation'}</div>
            <div><b>Started:</b> ${htmlEscape(q.startedAt ?: '')}</div>
            <div><b>Completed:</b> ${htmlEscape(q.completedAt ?: '')}</div>
            <div><b>Elapsed:</b> ${q.startedAtMs ? formatDuration((q.running ? now() : safeLong(q.completedAtMs, now())) - safeLong(q.startedAtMs, now())) : ''}</div>
            <div><b>Progress:</b> ${Math.min(idx, total)} / ${total}</div>
            <div><b>Completed/Dry:</b> ${completed}; <b>Failed:</b> ${failed}; <b>Warnings:</b> ${warned}</div>
            <div><b>Current message:</b> ${htmlEscape(q.message ?: '')}</div>
            <div><b>Last progress:</b> ${htmlEscape(q.lastProgressAtText ?: '')} — ${htmlEscape(q.lastProgress ?: '')}</div>
            <div><b>Expected continuation:</b> ${htmlEscape(q.expectedDescription ?: q.expectedHandler ?: 'none')}; <b>Recoveries:</b> ${safeInt(q.watchdogRecoveries, 0)}</div>
        </div>
    """

    if (!compact) {
        html << """
            <style>
                .exchange-table { border-collapse: collapse; width: 100%; margin-top: 10px; font-size: 12px; }
                .exchange-table th, .exchange-table td { border: 1px solid #ddd; padding: 6px; text-align: left; vertical-align: top; }
                .exchange-table th { background: #607D8B; color: white; }
                .exchange-table tr:nth-child(even) { background: #f5f5f5; }
                .nowrap { white-space: nowrap; }
            </style>
            <table class='exchange-table'>
                <thead>
                    <tr>
                        <th>#</th>
                        <th>Device</th>
                        <th>Status</th>
                        <th>Original</th>
                        <th>Target</th>
                        <th>Firmware</th>
                        <th>Cleanup / Get Info</th>
                        <th>Post-Restore</th>
                        <th>Message / Warnings</th>
                    </tr>
                </thead>
                <tbody>
        """

        order.eachWithIndex { did, i ->
            did = did.toString()
            def r = results[did] ?: [name: q.names?.get(did) ?: did, status: "Not started", originalDriver: q.originalTypes?.get(did)]
            def warningText = (r.warnings ?: []).collect { htmlEscape(it) }.join("<br>")
            def recoveryText = (r.recoveries ?: []).collect { htmlEscape(it) }.join("<br>")
            def msg = r.error ?: r.message ?: ""
            String cycleText = ""
            if (r.startedAtMs) {
                if (r.completedAtMs) {
                    cycleText = "Cycle: " + formatDuration(safeLong(r.completedAtMs, 0L) - safeLong(r.startedAtMs, 0L))
                } else if (q.running && q.currentDeviceId?.toString() == did) {
                    cycleText = "Running: " + formatDuration(now() - safeLong(r.startedAtMs, now()))
                }
            }
            def fwCell = r.firmwareStatus ? htmlEscape(r.firmwareStatus) : ""
            if (r.firmwareUpdateRequestedAtMs) {
                long fwEnd = r.firmwareUpdateEndedAtMs ? safeLong(r.firmwareUpdateEndedAtMs, 0L) : (q.running && q.currentDeviceId?.toString() == did ? now() : 0L)
                if (fwEnd > 0L) fwCell += "<br><span style='color:#666;'>${r.firmwareUpdateEndedAtMs ? 'update took' : 'waiting'}: ${htmlEscape(formatDuration(fwEnd - safeLong(r.firmwareUpdateRequestedAtMs, fwEnd)))}</span>"
            }
            if (r.firmwareBefore) fwCell += "<br><span style='color:#666;'>before: ${htmlEscape(firmwareSummary(r.firmwareBefore as Map))}</span>"
            def fwLatest = r.firmwareAfter ?: r.firmwareLatest
            if (fwLatest && fwLatest != r.firmwareBefore) fwCell += "<br><span style='color:#666;'>${r.firmwareAfter ? 'after' : 'latest'}: ${htmlEscape(firmwareSummary(fwLatest as Map))}</span>"
            html << """
                <tr>
                    <td class='nowrap'>${i + 1}</td>
                    <td><a href='/device/edit/${htmlEscape(did)}' target='_blank'>${htmlEscape(r.name ?: did)}</a></td>
                    <td class='nowrap'>${htmlEscape(r.status ?: '')}<br><span style='color:#666;'>${htmlEscape(r.phase ?: '')}</span>${cycleText ? '<br><span style="color:#666;">' + htmlEscape(cycleText) + '</span>' : ''}</td>
                    <td>${htmlEscape(r.originalDriver ?: '')}</td>
                    <td>${htmlEscape(r.targetDriver ?: '')}</td>
                    <td>${fwCell}</td>
                    <td>${htmlEscape((r.cleanupCommands ?: []).join(', '))}</td>
                    <td>${htmlEscape((r.postRestoreCommands ?: []).join(', '))}</td>
                    <td>${htmlEscape(msg)}${warningText ? '<br><span style="color:#b00020;">' + warningText + '</span>' : ''}${recoveryText ? '<br><span style="color:#8a4b00;">' + recoveryText + '</span>' : ''}</td>
                </tr>
            """
        }

        html << """
                </tbody>
            </table>
        """
    }

    return html.toString()
}

// -----------------------------------------------------------------------------
// General helpers
// -----------------------------------------------------------------------------

def selectedDeviceList() {
    if (!selectedDevices) return []
    def raw = selectedDevices instanceof Collection ? (selectedDevices as List) : [selectedDevices]
    def byId = new LinkedHashMap()
    raw.each { d ->
        def id = d?.id?.toString()
        if (id && !byId.containsKey(id)) byId[id] = d
    }
    return byId.values() as List
}

def findSelectedDeviceById(id) {
    id = id?.toString()
    return selectedDeviceList().find { d -> d?.id?.toString() == id }
}

def getResult(q, id) {
    q = q ?: [:]
    id = id?.toString()
    def results = q.results ?: [:]
    def r = results[id]
    if (!r) r = [id: id, name: q.names?.get(id) ?: id]
    return r
}

def safeLong(value, Long defaultValue = 0L, Long minValue = null, Long maxValue = null) {
    Long result = defaultValue
    try {
        if (value != null && value.toString().trim() != "") result = value.toString().toBigDecimal().toLong()
    } catch (Exception ignored) {
        result = defaultValue
    }
    if (minValue != null && result < minValue) result = minValue
    if (maxValue != null && result > maxValue) result = maxValue
    return result
}

def safeInt(value, Integer defaultValue = 0, Integer minValue = null, Integer maxValue = null) {
    Integer result = defaultValue
    try {
        if (value != null && value.toString().trim() != "") {
            result = value.toString().toBigDecimal().toInteger()
        }
    } catch (Exception ignored) {
        result = defaultValue
    }

    if (minValue != null && result < minValue) result = minValue
    if (maxValue != null && result > maxValue) result = maxValue
    return result
}

def urlEncodeComponent(value) {
    def s = value == null ? "" : value.toString()
    return s
        .replace("%", "%25")
        .replace(" ", "%20")
        .replace("&", "%26")
        .replace("?", "%3F")
        .replace("#", "%23")
        .replace("=", "%3D")
        .replace("+", "%2B")
        .replace("/", "%2F")
        .replace(":", "%3A")
        .replace("[", "%5B")
        .replace("]", "%5D")
}

def formatDuration(ms) {
    long total = ((Long) Math.max(0L, safeLong(ms, 0L) as long)).intdiv(1000L)
    long h = total.intdiv(3600L)
    long m = (total % 3600L).intdiv(60L)
    long sec = total % 60L
    if (h > 0L) return "${h}h ${m}m"
    if (m > 0L) return "${m}m ${sec}s"
    return "${sec}s"
}

// -----------------------------------------------------------------------------
// Operating profiles
// -----------------------------------------------------------------------------

def profileOptions() {
    return [
        "inovelli": "Inovelli Blue Series: firmware update + driver exchange",
        "otherZigbee": "Other Zigbee: firmware update + driver exchange",
        "exchangeOnly": "Driver exchange only (no firmware, generic commands)",
        "custom": "Custom (no preset; keep my settings)"
    ]
}

def profileDescription(String profile) {
    switch (profile) {
        case "inovelli":
            return "Firmware update with refresh() version probing and early completion detection; Get Info 'changed' verification; post-restore initialize() → configure(All) → refresh(All). Cleanup off. Enter your target firmware version below to skip current switches."
        case "otherZigbee":
            return "Firmware update without probing (most non-Inovelli drivers do not store the running version, so expect the full maximum wait); Get Info 'accepted' verification; post-restore configure() → refresh(). Cleanup off. Target skipping compares against Hubitat's softwareBuild Device Data."
        case "exchangeOnly":
            return "No firmware step. Device → Get Info → restore, then configure() → refresh(). Get Info 'accepted' verification. Cleanup off (turn individual deletions on if needed)."
        case "custom":
            return "No preset is applied; every option keeps its current value."
        default:
            return null
    }
}

def profilePresets() {
    def common = [
        cleanupScheduledJobsOpt: [type: "bool", value: false],
        cleanupChildDevicesOpt: [type: "bool", value: false],
        cleanupCurrentStatesOpt: [type: "bool", value: false],
        cleanupStateVariablesOpt: [type: "bool", value: false],
        continueIfFirmwareCommandFails: [type: "bool", value: false],
        skipWholeCycleAtTarget: [type: "bool", value: true],
        firmwareMaxWaitMinutes: [type: "number", value: 30],
        firmwarePollSeconds: [type: "number", value: 30],
        firmwarePostUpdateSettleSeconds: [type: "number", value: 90]
    ]
    return [
        inovelli: common + [
            runFirmwareUpdateOpt: [type: "bool", value: true],
            firmwareProbeOpt: [type: "bool", value: true],
            firmwareProbeIntervalMinutes: [type: "number", value: 5],
            firmwareMinWaitMinutes: [type: "number", value: 3],
            getInfoVerificationMode: [type: "enum", value: "changed"],
            runInitializeOpt: [type: "bool", value: true],
            runConfigureOpt: [type: "bool", value: true],
            runConfigureNoArgOpt: [type: "bool", value: false],
            runRefreshAllOpt: [type: "bool", value: true],
            runRefreshOpt: [type: "bool", value: false]
        ],
        otherZigbee: common + [
            runFirmwareUpdateOpt: [type: "bool", value: true],
            firmwareProbeOpt: [type: "bool", value: false],
            firmwareMinWaitMinutes: [type: "number", value: 5],
            getInfoVerificationMode: [type: "enum", value: "accepted"],
            runInitializeOpt: [type: "bool", value: false],
            runConfigureOpt: [type: "bool", value: false],
            runConfigureNoArgOpt: [type: "bool", value: true],
            runRefreshAllOpt: [type: "bool", value: false],
            runRefreshOpt: [type: "bool", value: true]
        ],
        exchangeOnly: common + [
            runFirmwareUpdateOpt: [type: "bool", value: false],
            getInfoVerificationMode: [type: "enum", value: "accepted"],
            runInitializeOpt: [type: "bool", value: false],
            runConfigureOpt: [type: "bool", value: false],
            runConfigureNoArgOpt: [type: "bool", value: true],
            runRefreshAllOpt: [type: "bool", value: false],
            runRefreshOpt: [type: "bool", value: true]
        ]
    ]
}

def applyProfilePreset(String profile) {
    def preset = profilePresets()[profile]
    if (!preset) return false
    preset.each { name, spec ->
        app.updateSetting(name.toString(), [type: spec.type, value: spec.value])
    }
    state.appliedProfile = profile
    log.info "Applied operating profile preset '${profile}' (${preset.size()} options)."
    return true
}

// Applies a preset only when the selection changes, so later manual edits are kept.
def applyProfileIfChanged() {
    def profile = appProfile?.toString()
    if (!profile || profile == state.appliedProfile?.toString()) return null
    if (profile == "custom") {
        state.appliedProfile = profile
        return null
    }
    return applyProfilePreset(profile) ? profile : null
}

def cleanupPlanText(Map q) {
    def o = q?.cleanupOptions ?: [:]
    def names = []
    if (o.scheduledJobs == true) names << "deleteAllScheduledJobs"
    if (o.childDevices == true) names << "deleteAllChildDevices"
    if (o.currentStates == true) names << "deleteAllCurrentStates"
    if (o.stateVariables == true) names << "deleteAllStates"
    return names ? names.join(", ") + ", then " : ""
}

def readinessCleanupText() {
    def names = []
    if (cleanupScheduledJobsOpt == true) names << "delete scheduled jobs"
    if (cleanupChildDevicesOpt == true) names << "delete child devices"
    if (cleanupCurrentStatesOpt == true) names << "delete current states"
    if (cleanupStateVariablesOpt == true) names << "delete state variables"
    return names ? names.join(", ") + ", then " : "no cleanup; "
}

def nowFormatted() {
    def tz = location.timeZone ?: TimeZone.getDefault()
    return new Date().format("yyyy-MM-dd HH:mm:ss", tz)
}

def normalizePath(String path) {
    if (!path) return "/"
    def p = path.trim()

    // Hubitat's Groovy sandbox may reject java.net.URL, so parse simple
    // absolute URLs with string operations instead of new URL(...).
    if (p.toLowerCase().startsWith("http://") || p.toLowerCase().startsWith("https://")) {
        int schemePos = p.indexOf("://")
        int pathStart = schemePos >= 0 ? p.indexOf("/", schemePos + 3) : -1
        p = pathStart >= 0 ? p.substring(pathStart) : "/"
    }

    int queryPos = p.indexOf("?")
    if (queryPos >= 0) p = p.substring(0, queryPos)

    int fragmentPos = p.indexOf("#")
    if (fragmentPos >= 0) p = p.substring(0, fragmentPos)

    if (!p.startsWith("/")) p = "/" + p
    return p ?: "/"
}

def getAttr(String tagHtml, String attrName) {
    if (!tagHtml || !attrName) return null
    def quoted = (tagHtml =~ /(?is)\b${java.util.regex.Pattern.quote(attrName)}\s*=\s*(["'])(.*?)\1/)
    if (quoted.find()) return htmlUnescape(quoted.group(2))
    def unquoted = (tagHtml =~ /(?is)\b${java.util.regex.Pattern.quote(attrName)}\s*=\s*([^\s>]+)/)
    if (unquoted.find()) return htmlUnescape(unquoted.group(1))
    return null
}

def findSelectedOption(String selectHtml, boolean returnMap = false) {
    if (!selectHtml) return returnMap ? null : null
    def options = []
    def matcher = (selectHtml =~ /(?is)<option\b[^>]*>.*?<\/option>/)
    while (matcher.find()) {
        def optionHtml = matcher.group(0)
        def value = getAttr(optionHtml, "value")
        def textValue = htmlUnescape(stripTags(optionHtml)).trim()
        def isSelected = optionHtml ==~ /(?is).*?\bselected(?:\s*=\s*(?:["']selected["']|selected))?\b.*?/
        options << [value: value ?: textValue, text: textValue, selected: isSelected]
    }
    def chosen = options.find { it.selected } ?: (options ? options[0] : null)
    if (returnMap) return chosen
    return chosen?.value
}

def stripTags(String html) {
    if (html == null) return ""
    return html.replaceAll(/(?is)<[^>]*>/, "")
}

def htmlUnescape(value) {
    if (value == null) return ""
    return value.toString()
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
}

def htmlEscape(value) {
    if (value == null) return ""
    return value.toString()
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}

def normalizeDriverText(value) {
    return htmlUnescape(value)
        ?.replaceAll(/\s+/, " ")
        ?.trim()
        ?.toLowerCase()
}
/**
 *  Zigbee Driver Exchange Utility
 *
 *  Version: 1.20
 *  Date: 2026-12-10
 *
 *  Purpose:
 *  - One-time maintenance utility to automate the manual Hubitat workflow (tuned for Inovelli Blue Series):
 *
 *      Update Firmware (on current OEM driver) -> wait up to N min or until the switch reports a new version
 *        -> Device -> Get Info -> poll/verify -> OEM/selected driver -> initialize/configure/refresh
 *
 *  v1.20:
 *  - Live status updates (Hubitat 2.3.7.114+). The status blocks on the main and status pages are tagged
 *    for Hubitat's server-side live update (ssr-location-state-<event>). The app sends a location event
 *    when a device starts, finishes, fails or is skipped (or on every step, if selected), and Hubitat
 *    calls processServerSideRender() to swap in a fresh status block without reloading the page.
 *
 *  v1.19:
 *  - Restores the optional cleanup commands on the temporary Device driver (delete scheduled jobs,
 *    child devices, current states, state variables). All default to OFF. They use new setting names,
 *    so values saved by v1.15 and earlier are not picked up again.
 *  - Adds an Operating profile selector that loads preset options:
 *      Inovelli Blue Series firmware update + exchange, Other Zigbee firmware update + exchange,
 *      Driver exchange only (generic commands), or Custom (no preset). Options can still be changed
 *      after a preset is loaded; a button re-applies the preset.
 *
 *  v1.18:
 *  - New option (default on): a device whose switch-reported firmware already matches a target version
 *    skips the whole cycle (no driver exchange, Get Info, or initialize/configure/refresh). Only the
 *    read-only pre-update refresh() probe is sent, so the version check is current.
 *  - Adds per-device cycle time (start to finish/fail/skip) and firmware update time to the status table,
 *    plus total queue elapsed time.
 *
 *  v1.17:
 *  - Fixes Get Info "changed" verification failing on devices whose firmware was already current
 *    (Get Info re-reports identical Device Data, so nothing "changes"). The "changed" mode now also
 *    passes when Hubitat's softwareBuild Device Data equals the version the switch itself reported
 *    (driver fwVersion), i.e. Get Info data agrees with the running firmware.
 *
 *  v1.16:
 *  - Adds a firmware phase that runs first, on the device's current (OEM) driver:
 *      1. optional pre-update refresh() probe so the driver re-reads the running version (fwVersion/fwDate),
 *      2. firmware baseline capture from /device/fullJson (optionally skip devices already at a target version),
 *      3. updateFirmware(),
 *      4. wait up to the configured maximum (default 30 min). Every poll reads fresh fullJson; every probe
 *         interval the app sends refresh() so the Inovelli driver re-reads Basic-cluster SW Build ID (state.fwVersion).
 *         A changed device-reported version (or a match with the target version) ends the wait early,
 *      5. a post-update settle period for the reboot/rejoin, then the normal driver exchange.
 *  - Removes the deletion commands (scheduled jobs / child devices / current states / state variables).
 *    The temporary Device-driver step now runs Get Info only.
 *  - Re-captures Device Data immediately before the Device-driver swap so Get Info "changed" verification
 *    is not satisfied by the firmware update itself.
 *  - Dry run now also reports each device's current firmware fields and whether it would be skipped.
 *
 *  v1.15:
 *  - Fixes a fast-callback race exposed by longer batches. The pending asynchronous command is now
 *    stored in atomicState before /device/runmethod is submitted, so a callback cannot arrive before
 *    the queue can see its token. A narrowly validated early-callback recovery path is also retained.
 *  - Adds a queue watchdog. If a scheduled continuation is lost, the watchdog resumes the exact
 *    expected handler; if no handler was recorded, it infers the safest continuation from the
 *    frozen queue phase and command index.
 *  - Adds a Resume / Kick Stalled Queue button for manual recovery without cancelling the batch.
 *  - Adds accurate per-device progress messages for each cleanup and post-restore command.
 *  - Retains the confirmed JSON command format, including typed ENUM arguments for configure(All)
 *    and refresh(All), and the execution order initialize(), configure(All), configure(),
 *    refresh(All), refresh().
 *
 *  IMPORTANT:
 *  - This app uses unsupported Hubitat internal web endpoints. Test on one non-critical
 *    device first. Take a hub backup before running on a large batch.
 *  - The app uses unsupported Hubitat internal JSON/form endpoints. It reads
 *    /device/fullJson/[id], resolves driver IDs, posts /device/update, verifies the saved Type,
 *    and invokes commands through /device/runmethod.
 *  - Deleting child devices can break dashboards/apps/rules that reference those child devices.
 *
 *  Installation:
 *  - Apps Code -> New App -> paste this file -> Save.
 *  - Apps -> Add User App -> "Zigbee Driver Exchange Utility".
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper

definition(
    name: "Zigbee Driver Exchange Utility",
    namespace: "JohnFLand",
    author: "John Land",
    description: "Update Zigbee (Inovelli Blue Series) firmware, wait for the new version, then exchange drivers through the built-in Device driver, run Get Info, restore and initialize the selected driver.",
    category: "Utility",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: "",
    importUrl: "https://raw.githubusercontent.com/JohnFLand/Inovelli-Blue-FW-updater-for-Hubitat/refs/heads/main/Zigbee_Driver_Exchange_Utility.groovy"
)

preferences {
    page(name: "mainPage")
    page(name: "statusPage")
}

def mainPage() {
    dynamicPage(name: "mainPage", title: "Zigbee Driver Exchange Utility", install: true, uninstall: true) {
        section("Read This First") {
            paragraph """
                <div style='border:1px solid #b00020;background:#fff5f5;border-radius:6px;padding:10px;'>
                    <b>Danger / unsupported:</b> This app automates the manual Device Type exchange by posting to Hubitat internal pages.
                    Test on 1 device first. Take a hub backup before running this on ~50 devices.
                    Firmware updates cannot be undone from here, and Hubitat flashes whatever image it currently offers for the device.
                    Devices run strictly one at a time; a batch of ~50 can take many hours.
                </div>
            """
        }

        section("Operating Profile") {
            input "appProfile", "enum",
                title: "Operating profile",
                description: "Selecting a profile loads its preset options below. You can still change any option afterwards.",
                options: profileOptions(),
                required: false,
                submitOnChange: true
            def applied = applyProfileIfChanged()
            if (applied) paragraph "<span style='color:#2e7d32;'>Loaded the <b>${htmlEscape(profileOptions()[applied] ?: applied)}</b> preset.</span>"
            def profileHelp = profileDescription(appProfile?.toString())
            if (profileHelp) paragraph profileHelp
            if (appProfile && appProfile != "custom") {
                input "applyProfileBtn", "button", title: "Re-apply ${profileOptions()[appProfile] ?: appProfile} preset"
            }
        }

        section("Devices") {
            input "selectedDevices", "capability.*",
                title: "Select devices to exchange",
                description: "Start with one test device. Selection changes are saved immediately; verify the exact queue shown below before Start.",
                multiple: true,
                required: true,
                submitOnChange: true
        }

        section("Driver Selection") {
            paragraph """
                <div style='border:1px solid #ddd;background:#fafafa;border-radius:6px;padding:8px;'>
                    v1.16 uses <code>/device/update</code> for Type changes and verifies each change with <code>/device/fullJson/[id]</code>
                    before Get Info or post-restore commands are allowed to run. Every device command uses the confirmed asynchronous JSON route:
                    <code>POST http://127.0.0.1:8080/device/runmethod</code> with <code>Content-Type: application/json</code>
                    and a body containing <code>id</code>, <code>method</code>, and <code>args</code>.
                </div>
            """

            input "genericDeviceDriverName", "string",
                title: "Temporary driver name",
                description: "Usually exactly: Device",
                defaultValue: "Device",
                required: true

            input "genericDeviceTypeIdOverride", "string",
                title: "Optional temporary driver deviceTypeId override",
                description: "Leave blank unless the app cannot discover the built-in Device driver ID. The status/logs will show catalog matches when debug is enabled.",
                required: false

            input "genericDeviceTypeReadableTypeOverride", "enum",
                title: "Optional temporary driver readable type override",
                description: "Leave Auto unless the hub rejects the update. Built-in drivers normally use System; custom drivers normally use User.",
                options: ["": "Auto", "System": "System / built-in", "User": "User / custom"],
                defaultValue: "",
                required: false

            input "restoreMode", "enum",
                title: "Restore target after Get Info",
                options: [
                    "original": "Restore each device to the original Type detected at start",
                    "specific": "Restore every device to the specific Type name below"
                ],
                defaultValue: "original",
                required: true,
                submitOnChange: true

            if ((restoreMode ?: "original") == "specific") {
                input "targetDriverName", "string",
                    title: "Specific target driver Type name",
                    description: "Must match the driver display name. If the app cannot discover it, use the optional deviceTypeId override below.",
                    required: true

                input "targetDeviceTypeIdOverride", "string",
                    title: "Optional target driver deviceTypeId override",
                    description: "Leave blank unless the app cannot discover the target driver ID.",
                    required: false

                input "targetDeviceTypeReadableTypeOverride", "enum",
                    title: "Optional target driver readable type override",
                    description: "Leave Auto unless the hub rejects the update. Custom/user drivers normally use User.",
                    options: ["": "Auto", "System": "System / built-in", "User": "User / custom"],
                    defaultValue: "",
                    required: false
            }

            input "deviceUpdatePath", "string",
                title: "Internal device update path",
                description: "Advanced. Default /device/update.",
                defaultValue: "/device/update",
                required: true

            input "deviceCommandPath", "string",
                title: "Internal device command path",
                description: "Advanced. Default /device/runmethod.",
                defaultValue: "/device/runmethod",
                required: true

            input "logDriverCatalogDebug", "bool",
                title: "Log driver catalog/discovery details",
                description: "Enable if the app cannot resolve Device or your target driver name.",
                defaultValue: false
        }

        section("Firmware Update (runs first, on the device's current OEM driver)") {
            input "runFirmwareUpdateOpt", "bool",
                title: "Run updateFirmware() before the driver exchange",
                description: "Requires the current driver to expose an updateFirmware command (the Inovelli Blue Series drivers do).",
                defaultValue: true,
                submitOnChange: true

            if (runFirmwareUpdateOpt != false) {
                input "firmwareMaxWaitMinutes", "number",
                    title: "Maximum minutes to wait for the firmware update",
                    description: "Default 30. If no new version is detected by then, the app records a warning and continues with the driver exchange.",
                    defaultValue: 30,
                    range: "5..120"

                input "firmwareProbeOpt", "bool",
                    title: "Probe the running version with refresh() during the wait",
                    description: "Recommended. The Inovelli driver only re-reads fwVersion when refresh() runs, so without probing the app usually cannot detect completion and waits the full maximum.",
                    defaultValue: true,
                    submitOnChange: true

                if (firmwareProbeOpt != false) {
                    input "firmwareProbeIntervalMinutes", "number",
                        title: "Minutes between refresh() version probes",
                        description: "Default 5. The first probe runs this many minutes after updateFirmware is accepted.",
                        defaultValue: 5,
                        range: "2..30"
                }

                input "firmwarePollSeconds", "number",
                    title: "Seconds between firmware Device Data polls",
                    description: "Default 30. Polls read /device/fullJson only; they send nothing to the switch.",
                    defaultValue: 30,
                    range: "10..120"

                input "firmwareMinWaitMinutes", "number",
                    title: "Minimum minutes before a platform-only indicator is trusted",
                    description: "Default 3. Applies only when the driver's own fwVersion is not visible and the app has to rely on Hubitat's softwareBuild Device Data.",
                    defaultValue: 3,
                    range: "1..30"

                input "firmwarePostUpdateSettleSeconds", "number",
                    title: "Seconds to wait after a new version is detected",
                    description: "Default 90. Lets the switch finish rebooting/rejoining before the Type change.",
                    defaultValue: 90,
                    range: "15..600"

                input "firmwareTargetVersions", "string",
                    title: "Optional target firmware version(s)",
                    description: "Comma-separated exact values, e.g. 3.04 or 3.04, 01020304. Devices already reporting a listed value skip the update and wait; a device that reaches a listed value ends its wait early.",
                    required: false

                input "skipWholeCycleAtTarget", "bool",
                    title: "Skip the whole cycle for devices already at a target version",
                    description: "On = no driver exchange, Get Info, or initialize/configure/refresh for those devices. Off = skip only updateFirmware and still run the exchange. Has no effect unless a target version is entered.",
                    defaultValue: true

                input "continueIfFirmwareCommandFails", "bool",
                    title: "Continue the driver exchange if updateFirmware() is rejected",
                    description: "Off = treat a rejected updateFirmware command as a device failure.",
                    defaultValue: false
            }
        }

        section("Cleanup and Get Info While Temporarily Using Device Driver") {
            paragraph "Optional cleanup commands run first (all off by default), then Get Info runs as the final temporary Device-driver command. The app polls fresh Device Data and may fetch Device Detail HTML as a supplemental verification source; that server-side fetch does not run browser JavaScript."

            input "cleanupScheduledJobsOpt", "bool",
                title: "Delete scheduled jobs",
                defaultValue: false

            input "cleanupChildDevicesOpt", "bool",
                title: "Delete child devices",
                description: "Dangerous: rules, dashboards and apps that use those child devices will break. Leave off unless you are sure.",
                defaultValue: false

            input "cleanupCurrentStatesOpt", "bool",
                title: "Delete current states / attributes",
                defaultValue: false

            input "cleanupStateVariablesOpt", "bool",
                title: "Delete driver state variables",
                defaultValue: false

            input "getInfoVerificationMode", "enum",
                title: "Get Info verification",
                description: "The generic mode does not assume every Zigbee device reports the same fingerprint fields. Strict modes are available for testing.",
                options: [
                    "accepted": "Command accepted; warn if no visible Device Data change (recommended for mixed devices)",
                    "changed": "Require a Device Data change, or softwareBuild matching the switch-reported fwVersion",
                    "inClusters": "Require In Clusters to be present"
                ],
                defaultValue: "accepted",
                required: true
        }

        section("After Restoring Target Driver") {
            input "runInitializeOpt", "bool",
                title: "Run initialize()",
                defaultValue: true

            input "runConfigureOpt", "bool",
                title: "Run configure(All)",
                description: "Passes the ENUM value All to drivers that expose the extended configure command. Normally select this or configure(), not both.",
                defaultValue: true

            input "runConfigureNoArgOpt", "bool",
                title: "Run configure()",
                description: "For standard drivers whose Configure command has no parameter. Normally select this or configure(All), not both.",
                defaultValue: false

            input "runRefreshAllOpt", "bool",
                title: "Run refresh(All)",
                description: "Passes the ENUM value All to the driver's refresh command.",
                defaultValue: true

            input "runRefreshOpt", "bool",
                title: "Run refresh()",
                description: "Runs separately even when refresh(All) is also selected.",
                defaultValue: true
        }

        section("Timing") {
            input "saveSettleSeconds", "number",
                title: "Seconds to wait after each driver save",
                description: "Default 5 seconds. Increase if Hubitat is slow to show the new command list after Type changes.",
                defaultValue: 5,
                range: "2..120"

            input "getInfoSettleSeconds", "number",
                title: "Seconds to keep the Device driver active after each Get Info attempt",
                description: "Default 15 seconds. The app polls fresh Device Data while the temporary Device driver remains active.",
                defaultValue: 15,
                range: "3..120"

            input "getInfoPollSeconds", "number",
                title: "Seconds between Get Info verification polls",
                description: "Default 2 seconds. Each poll bypasses the fullJson cache.",
                defaultValue: 2,
                range: "1..15"

            input "getInfoMaxAttempts", "number",
                title: "Maximum Get Info attempts",
                description: "Default 2. Applies only to strict verification modes.",
                defaultValue: 2,
                range: "1..5"

            input "postCommandSpacingSeconds", "number",
                title: "Seconds between post-restore commands",
                description: "Default 5 seconds to avoid flooding the Zigbee device with configure/refresh traffic.",
                defaultValue: 5,
                range: "1..60"

            input "deviceDataSettleSeconds", "number",
                title: "Seconds to wait after the final device command",
                description: "Default 20 seconds to allow Zigbee replies and Device Data updates before advancing.",
                defaultValue: 20,
                range: "5..180"

            input "betweenDeviceSeconds", "number",
                title: "Seconds to wait between devices",
                description: "Default 20 seconds. Increase to be gentle on the Zigbee mesh.",
                defaultValue: 20,
                range: "5..600"

            input "watchdogStallSeconds", "number",
                title: "Seconds before the queue watchdog attempts recovery",
                description: "Default 90 seconds. The watchdog never interrupts an active command before its normal 60-second callback timeout; it only recovers a lost continuation or an overdue callback.",
                defaultValue: 90,
                range: "60..600"

            input "stopOnFirstFailure", "bool",
                title: "Stop queue on first device failure",
                defaultValue: true
        }

        section("Hub Security") {
            paragraph "Only needed if Hub Security/login is enabled for the Hubitat web UI."
            input "hubSecurityEnabled", "bool",
                title: "Hub Security enabled",
                defaultValue: false,
                submitOnChange: true

            if (hubSecurityEnabled) {
                input "hubSecurityUser", "text",
                    title: "Hub Security username",
                    required: true

                input "hubSecurityPassword", "password",
                    title: "Hub Security password",
                    required: true
            }
        }

        section("Safety") {
            input "dryRun", "bool",
                title: "Dry run only",
                description: "Recommended first pass. It builds the queue and detects/restores driver names, but does not post changes.",
                defaultValue: true,
                submitOnChange: true

            if (dryRun == false) {
                input "confirmPhrase", "string",
                    title: "Type EXCHANGE to enable the Start button",
                    description: "This prevents accidental runs.",
                    required: true
            }

            input "enableDebugLogging", "bool",
                title: "Enable debug logging",
                defaultValue: false
        }

        section("Live Status") {
            input "liveStatusMode", "enum",
                title: "Live status updates",
                description: "Needs Hubitat 2.3.7.114 or newer. Each update is a location event named ${liveStatusEventName()}, visible in the Location event log.",
                options: [
                    "device": "When each device starts, finishes, fails or is skipped (about 2 events per device)",
                    "step": "On every step, including firmware-wait polls (live timers; many more events)",
                    "off": "Off (use Refresh Status Page)"
                ],
                defaultValue: "device",
                required: false
        }

        section("Run") {
            if (state.driverExchange?.running) {
                paragraph liveStatusHtml(true)
                input "resumeBtn", "button", title: "Resume / Kick Stalled Queue"
                input "cancelBtn", "button", title: "Cancel Running Queue"
            } else if (state.appInstalled != true) {
                paragraph """
                    <div style='border:1px solid #b00020;background:#fff5f5;border-radius:6px;padding:10px;'>
                        <b>App installation is not complete.</b><br>
                        Click <b>Done</b> at the bottom of this page, then reopen the app. Hubitat does not reliably execute
                        scheduled <code>runIn()</code> handlers from an app's initial, not-yet-installed preferences page.
                    </div>
                """
                if (state.driverExchange) {
                    input "clearBtn", "button", title: "Clear Saved Status"
                }
            } else {
                paragraph renderReadinessHtml()
                input "startBtn", "button", title: dryRun ? "Start Dry Run" : "START DRIVER EXCHANGE"
                if (state.driverExchange) {
                    input "clearBtn", "button", title: "Clear Saved Status"
                }
            }

            href name: "openStatus",
                title: "Open Status Page",
                description: "View detailed queue status.",
                page: "statusPage"
        }
    }
}

def statusPage() {
    dynamicPage(name: "statusPage", title: "Zigbee Driver Exchange Status", install: false, uninstall: false) {
        section("Status") {
            paragraph liveStatusHtml(false)
        }

        section("Actions") {
            href name: "refreshStatus",
                title: "Refresh Status Page",
                description: "Reload status.",
                page: "statusPage"

            if (state.driverExchange?.running) {
                input "resumeBtn", "button", title: "Resume / Kick Stalled Queue"
                input "cancelBtn", "button", title: "Cancel Running Queue"
            } else if (state.driverExchange) {
                input "clearBtn", "button", title: "Clear Saved Status"
            }

            href name: "backMain",
                title: "Back to Main Page",
                description: "Return to settings.",
                page: "mainPage"
        }
    }
}

def installed() {
    state.appInstalled = true
    log.info "Installed ${app.name}"
    initialize()
}

def updated() {
    state.appInstalled = true
    log.info "Updated ${app.name}"
    // v1.19: legacy cleanup settings (default ON in v1.15) are replaced by new, default-OFF settings.
    ["deleteScheduledJobsOpt", "deleteChildDevicesOpt", "deleteCurrentStatesOpt", "deleteStateVariablesOpt"].each {
        if (settings?.containsKey(it)) app.removeSetting(it)
    }
    initialize()
}

def initialize() {
    // No subscriptions are needed. If the app code was updated while a queue was running,
    // re-arm the independent watchdog so the frozen queue can still recover.
    if (state.driverExchange?.running) scheduleDriverExchangeWatchdog()
}

def appButtonHandler(btn) {
    switch (btn) {
        case "startBtn":
            startDriverExchangeQueue()
            break
        case "cancelBtn":
            cancelDriverExchangeQueue()
            break
        case "resumeBtn":
            resumeDriverExchangeQueue("manual button")
            break
        case "clearBtn":
            clearDriverExchangeStatus()
            break
        case "applyProfileBtn":
            if (appProfile && appProfile != "custom") applyProfilePreset(appProfile.toString())
            break
        default:
            log.warn "Unknown button: ${btn}"
    }
}

// -----------------------------------------------------------------------------
// Queue scheduling, pending-command state, and recovery
// -----------------------------------------------------------------------------

def currentPendingDeviceCommand() {
    try {
        def p = atomicState.driverExchangePendingCommand
        return p instanceof Map ? (p as Map) : null
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Could not read atomic pending command: ${e.message}"
        return null
    }
}

def storePendingDeviceCommand(Map pending) {
    atomicState.driverExchangePendingCommand = pending ?: null
}

def clearPendingDeviceCommand(String token = null) {
    try {
        def current = currentPendingDeviceCommand()
        if (token == null || current?.token?.toString() == token.toString()) {
            atomicState.driverExchangePendingCommand = null
        }
    } catch (Exception e) {
        log.warn "Could not clear atomic pending command: ${e.message}"
    }
}

def scheduleDriverExchangeWatchdog() {
    unschedule("driverExchangeWatchdog")
    if (state.driverExchange?.running) runIn(30, "driverExchangeWatchdog")
}

def markExchangeProgress(Map q, String description = null) {
    q = q ?: (state.driverExchange ?: [:])
    q.lastProgressAt = now()
    q.lastProgressAtText = nowFormatted()
    if (description) q.lastProgress = description
    return q
}

def scheduleExchangeStep(Map q, int delaySeconds, String handler, String description = null) {
    q = q ?: (state.driverExchange ?: [:])
    int delay = Math.max(1, delaySeconds)
    q.expectedHandler = handler
    q.expectedDueAtMs = now() + (delay * 1000L)
    q.expectedDescription = description ?: handler
    q = markExchangeProgress(q, "Scheduled ${q.expectedDescription}")
    state.driverExchange = q
    runIn(delay, handler)
    scheduleDriverExchangeWatchdog()
    publishLiveStatus(q.expectedDescription?.toString() ?: handler, true)
}

def beginExchangeHandler(String handler) {
    def q = state.driverExchange ?: [:]
    if (q.expectedHandler?.toString() == handler) {
        q.expectedHandler = null
        q.expectedDueAtMs = null
        q.expectedDescription = null
    }
    q = markExchangeProgress(q, "Entered ${handler}")
    state.driverExchange = q
    scheduleDriverExchangeWatchdog()
    return q
}

def exchangeHandlerNames() {
    return [
        "driverExchangeNextDevice",
        "driverExchangeFirmwarePrep",
        "driverExchangeFirmwareBaseline",
        "driverExchangeFirmwareWaitStep",
        "driverExchangeSetGenericPhase",
        "driverExchangeCleanupPhase",
        "driverExchangeRestorePhase",
        "driverExchangePostRestorePhase",
        "driverExchangeCleanupCommandStep",
        "driverExchangePostCommandStep",
        "driverExchangeFinalizeDevice"
    ]
}

def unscheduleAllExchangeHandlers(boolean includeWatchdog = true) {
    exchangeHandlerNames().each { unschedule(it) }
    unschedule("deviceCommandTimeout")
    if (includeWatchdog) unschedule("driverExchangeWatchdog")
}

def inferExchangeContinuation(Map q) {
    q = q ?: [:]
    if (!q.currentDeviceId) return "driverExchangeNextDevice"
    if (q.activeCommandPhase?.toString() == "cleanup") return "driverExchangeCleanupCommandStep"
    if (q.activeCommandPhase?.toString() == "post-restore") return "driverExchangePostCommandStep"

    def result = getResult(q, q.currentDeviceId?.toString())
    switch (result?.phase?.toString()) {
        case "firmware-prep":
            // Pre-update probe was lost or completed without a recorded continuation. Re-capturing the
            // baseline and submitting updateFirmware is safe; a duplicate Image Notify is harmless.
            return "driverExchangeFirmwareBaseline"
        case "firmware-update":
            return "driverExchangeFirmwareWaitStep"
        case "firmware-settle":
            return "driverExchangeSetGenericPhase"
        case "set-generic":
            return result?.changedToGeneric == true ? "driverExchangeCleanupPhase" : "driverExchangeSetGenericPhase"
        case "verify-generic-and-cleanup":
            return (q.activeCommandQueue ?: []) ? "driverExchangeCleanupCommandStep" : "driverExchangeRestorePhase"
        case "restore-target":
            return "driverExchangePostRestorePhase"
        case "verify-target-and-post-restore":
            if ((result?.status ?: "").toString() == "Waiting for Zigbee data") return "driverExchangeFinalizeDevice"
            return (q.activeCommandQueue ?: []) ? "driverExchangePostCommandStep" : "driverExchangeFinalizeDevice"
        case "done":
            return "driverExchangeNextDevice"
        default:
            return null
    }
}

def invokeExchangeContinuation(String handler) {
    switch (handler) {
        case "driverExchangeNextDevice": driverExchangeNextDevice(); break
        case "driverExchangeFirmwarePrep": driverExchangeFirmwarePrep(); break
        case "driverExchangeFirmwareBaseline": driverExchangeFirmwareBaseline(); break
        case "driverExchangeFirmwareWaitStep": driverExchangeFirmwareWaitStep(); break
        case "driverExchangeSetGenericPhase": driverExchangeSetGenericPhase(); break
        case "driverExchangeCleanupPhase": driverExchangeCleanupPhase(); break
        case "driverExchangeCleanupCommandStep": driverExchangeCleanupCommandStep(); break
        case "driverExchangeRestorePhase": driverExchangeRestorePhase(); break
        case "driverExchangePostRestorePhase": driverExchangePostRestorePhase(); break
        case "driverExchangePostCommandStep": driverExchangePostCommandStep(); break
        case "driverExchangeFinalizeDevice": driverExchangeFinalizeDevice(); break
        default: log.warn "Cannot invoke unknown driver-exchange continuation '${handler}'."
    }
}

def resumeDriverExchangeQueue(String source = "manual") {
    def q = state.driverExchange ?: [:]
    if (!q.running) {
        log.warn "Resume requested, but no driver exchange queue is running."
        return
    }

    def pending = currentPendingDeviceCommand()
    if (pending) {
        q.message = "Resume requested from ${source}, but ${pending.display ?: pending.cmd} is still awaiting its callback; no duplicate command was sent."
        state.driverExchange = q
        log.warn q.message
        scheduleDriverExchangeWatchdog()
        return
    }

    String handler = q.expectedHandler?.toString() ?: inferExchangeContinuation(q)
    if (!handler) {
        q.message = "Resume requested from ${source}, but the queue phase could not be mapped safely. Cancel and manually verify the current device Type."
        state.driverExchange = q
        log.error q.message
        return
    }

    unschedule(handler)
    q.expectedHandler = null
    q.expectedDueAtMs = null
    q.expectedDescription = null
    q.watchdogRecoveries = safeInt(q.watchdogRecoveries, 0, 0, 9999) + 1
    q.message = "${source.capitalize()} recovery ${q.watchdogRecoveries}: resuming ${handler}."
    def id = q.currentDeviceId?.toString()
    if (id) {
        def result = getResult(q, id)
        result.recoveries = (result.recoveries ?: []) + [q.message]
        result.message = q.message
        q.results[id] = result
    }
    q = markExchangeProgress(q, q.message)
    state.driverExchange = q
    log.warn q.message
    invokeExchangeContinuation(handler)
}

def driverExchangeWatchdog() {
    def q = state.driverExchange ?: [:]
    if (!q.running) return

    int stallSeconds = safeInt(q.watchdogStallSeconds, 90, 60, 600)
    long nowMs = now()
    def pending = currentPendingDeviceCommand()
    if (pending) {
        long submittedAt = safeLong(pending.submittedAtMs, 0L)
        long ageMs = submittedAt > 0L ? Math.max(0L, nowMs - submittedAt) : 0L
        if (submittedAt > 0L && ageMs >= Math.max(75, stallSeconds) * 1000L) {
            log.warn "Queue watchdog found an overdue pending command after ${(ageMs / 1000L) as int}s: ${pending.display} on device ${pending.deviceId}. Recording a timeout so the queue can continue."
            clearPendingDeviceCommand(pending.token?.toString())
            recordAsyncCommandResult(false, pending as Map, "Queue watchdog received no asynchronous JSON callback after ${(ageMs / 1000L) as int} seconds.", null)
            return
        }
        scheduleDriverExchangeWatchdog()
        return
    }

    long dueAt = safeLong(q.expectedDueAtMs, 0L)
    long lastProgress = safeLong(q.lastProgressAt, 0L)
    boolean expectedOverdue = q.expectedHandler && dueAt > 0L && nowMs >= dueAt + (stallSeconds * 1000L)
    boolean noExpectedStalled = !q.expectedHandler && lastProgress > 0L && nowMs >= lastProgress + (stallSeconds * 1000L)

    if (expectedOverdue || noExpectedStalled) {
        resumeDriverExchangeQueue("watchdog")
        return
    }
    scheduleDriverExchangeWatchdog()
}

// -----------------------------------------------------------------------------
// Queue lifecycle
// -----------------------------------------------------------------------------

def startDriverExchangeQueue() {
    if (state.appInstalled != true) {
        log.error "Start refused: this app instance has not completed installation. Click Done, reopen the app, and start again."
        state.driverExchange = [
            running: false,
            completed: false,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: 0,
            index: 0,
            order: [],
            names: [:],
            results: [:],
            message: "Not started: app installation is incomplete. Click Done, reopen the app, and start again."
        ]
        return
    }

    if (state.driverExchange?.running) {
        log.warn "Start requested but queue is already running."
        return
    }

    if (!dryRun && confirmPhrase?.trim() != "EXCHANGE") {
        state.driverExchange = [
            running: false,
            completed: false,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: 0,
            index: 0,
            order: [],
            names: [:],
            results: [:],
            message: "Not started. Confirmation phrase must be exactly EXCHANGE when Dry run is off."
        ]
        log.warn state.driverExchange.message
        return
    }

    // selectedDevices is a settings value. Snapshot and deduplicate it now; every later
    // phase uses only this frozen ID list and never re-reads the selector.
    def devices = selectedDeviceList()
    if (!devices) {
        state.driverExchange = [
            running: false,
            completed: true,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: 0,
            index: 0,
            order: [],
            names: [:],
            results: [:],
            message: "No selected devices."
        ]
        return
    }

    unscheduleAllExchangeHandlers()
    clearPendingDeviceCommand()

    def order = []
    def names = [:]
    def deviceFallbacks = [:]
    def originalTypes = [:]
    def originalTypeSpecs = [:]

    devices.each { device ->
        def id = device.id.toString()
        order << id
        names[id] = device.displayName ?: device.label ?: device.name ?: id
        deviceFallbacks[id] = [
            name: device.name ?: names[id],
            label: device.label ?: "",
            deviceNetworkId: device.deviceNetworkId ?: ""
        ]
        def originalSpec = detectCurrentDriverSpec(device) ?: [:]
        originalTypes[id] = originalSpec.name ?: detectCurrentDriverName(device) ?: ""
        originalTypeSpecs[id] = originalSpec
    }

    def genericName = genericDeviceDriverName?.trim() ?: "Device"
    def genericSpec
    try {
        genericSpec = resolveGenericDriverSpec(genericName)
        if (!genericSpec?.id) throw new RuntimeException("Could not resolve temporary driver '${genericName}'.")
    } catch (Exception e) {
        state.driverExchange = [
            running: false,
            completed: false,
            cancelled: false,
            startedAt: nowFormatted(),
            completedAt: nowFormatted(),
            total: order.size(),
            index: 0,
            order: order,
            names: names,
            results: [:],
            message: "Not started: ${e.message}"
        ]
        log.error state.driverExchange.message
        return
    }

    // Proven command route: asynchronous application/json POST to the hub's internal
    // web service on 127.0.0.1:8080. Commands are carried in the JSON request body.
    def commandBaseUrl = "http://127.0.0.1:8080"

    state.driverExchange = [
        running: true,
        completed: false,
        cancelled: false,
        dryRun: dryRun == true,
        startedAt: nowFormatted(),
        completedAt: null,
        total: order.size(),
        index: 0,
        currentDeviceId: null,
        order: order,
        names: names,
        deviceFallbacks: deviceFallbacks,
        originalTypes: originalTypes,
        originalTypeSpecs: originalTypeSpecs,
        targetMode: restoreMode ?: "original",
        specificTarget: targetDriverName?.trim(),
        genericDriver: genericName,
        genericDriverSpec: genericSpec,
        updatePath: normalizePath(deviceUpdatePath ?: "/device/update"),
        commandPath: normalizePath(deviceCommandPath ?: "/device/runmethod"),
        commandBaseUrl: commandBaseUrl,
        saveSettleSeconds: safeInt(saveSettleSeconds, 5, 2, 120),
        cleanupCommandSpacingSeconds: 1,
        firmwareEnabled: runFirmwareUpdateOpt != false,
        firmwareProbe: firmwareProbeOpt != false,
        firmwareMaxWaitMinutes: safeInt(firmwareMaxWaitMinutes, 30, 5, 120),
        firmwareProbeIntervalMinutes: safeInt(firmwareProbeIntervalMinutes, 5, 2, 30),
        firmwarePollSeconds: safeInt(firmwarePollSeconds, 30, 10, 120),
        firmwareMinWaitMinutes: safeInt(firmwareMinWaitMinutes, 3, 1, 30),
        firmwarePostUpdateSettleSeconds: safeInt(firmwarePostUpdateSettleSeconds, 90, 15, 600),
        firmwareProbeSettleSeconds: 20,
        firmwareTargets: parseFirmwareTargets(firmwareTargetVersions),
        continueIfFirmwareCommandFails: continueIfFirmwareCommandFails == true,
        skipWholeCycleAtTarget: skipWholeCycleAtTarget != false,
        startedAtMs: now(),
        getInfoSettleSeconds: safeInt(getInfoSettleSeconds, 15, 3, 120),
        getInfoPollSeconds: safeInt(getInfoPollSeconds, 2, 1, 15),
        getInfoMaxAttempts: safeInt(getInfoMaxAttempts, 2, 1, 5),
        getInfoVerificationMode: (getInfoVerificationMode ?: "accepted").toString(),
        postCommandSpacingSeconds: safeInt(postCommandSpacingSeconds, 5, 1, 60),
        deviceDataSettleSeconds: safeInt(deviceDataSettleSeconds, 20, 5, 180),
        betweenDeviceSeconds: safeInt(betweenDeviceSeconds, 20, 5, 600),
        watchdogStallSeconds: safeInt(watchdogStallSeconds, 90, 60, 600),
        watchdogRecoveries: 0,
        lastProgressAt: now(),
        lastProgressAtText: nowFormatted(),
        lastProgress: "Queue initialized",
        expectedHandler: null,
        expectedDueAtMs: null,
        expectedDescription: null,
        stopOnFirstFailure: stopOnFirstFailure != false,
        cleanupOptions: [
            scheduledJobs: cleanupScheduledJobsOpt == true,
            childDevices: cleanupChildDevicesOpt == true,
            currentStates: cleanupCurrentStatesOpt == true,
            stateVariables: cleanupStateVariablesOpt == true
        ],
        postOptions: [
            configureAll: runConfigureOpt != false,
            configureNoArg: runConfigureNoArgOpt == true,
            initialize: runInitializeOpt != false,
            refreshAll: runRefreshAllOpt != false,
            refresh: runRefreshOpt != false
        ],
        results: [:],
        message: dryRun ? "Dry run started. No device Type changes or commands will be posted." : "Driver exchange queue started."
    ]

    def queueText = order.collect { did -> "${names[did]} [${did}]" }.join(" | ")
    log.warn "${state.driverExchange.message} Devices=${order.size()}; Queue=${queueText}; Firmware=${state.driverExchange.firmwareEnabled ? 'updateFirmware, max ' + state.driverExchange.firmwareMaxWaitMinutes + ' min, probe=' + state.driverExchange.firmwareProbe + ', targets=' + state.driverExchange.firmwareTargets : 'skipped'}; Generic='${genericName}' [${genericSpec.id}/${genericSpec.readableType}]; RestoreMode=${state.driverExchange.targetMode}; CommandTransport=ASYNC_JSON_LOOPBACK ${commandBaseUrl}"
    scheduleDriverExchangeWatchdog()
    publishLiveStatus("Queue started (${order.size()} device(s))")

    // Begin the first phase synchronously. This both avoids an unnecessary initial scheduler
    // dependency and produces an immediate log entry. All later settle/spacing phases still use
    // runIn(), after the app has been verified as fully installed.
    driverExchangeNextDevice()
}

def cancelDriverExchangeQueue() {
    unscheduleAllExchangeHandlers()
    clearPendingDeviceCommand()

    def q = state.driverExchange ?: [:]
    q.running = false
    q.completed = false
    q.cancelled = true
    q.completedAt = nowFormatted()
    q.message = "Queue cancelled. If a device was mid-exchange, manually verify its current Type."
    state.driverExchange = q
    log.warn q.message
    publishLiveStatus("Queue cancelled")
}

def clearDriverExchangeStatus() {
    if (state.driverExchange?.running) {
        cancelDriverExchangeQueue()
    }
    state.remove("driverExchange")
}

def driverExchangeNextDevice() {
    def q = beginExchangeHandler("driverExchangeNextDevice") ?: [:]
    if (!q.running) return
    if (enableDebugLogging) log.debug "Entered driverExchangeNextDevice: index=${q.index ?: 0}, total=${q.total ?: 0}"

    def order = q.order ?: []
    int idx = safeInt(q.index, 0, 0, 99999)

    if (idx >= order.size()) {
        finishDriverExchangeQueue(q)
        return
    }

    def id = order[idx].toString()
    def result = getResult(q, id)
    result.id = id
    result.name = q.names?.get(id) ?: id
    result.startedAt = nowFormatted()
    result.startedAtMs = now()
    result.completedAtMs = null
    result.firmwareUpdateRequestedAtMs = null
    result.firmwareUpdateEndedAtMs = null
    result.status = "Starting"
    result.phase = q.firmwareEnabled ? "firmware-prep" : "set-generic"
    result.firmwareStatus = q.firmwareEnabled ? "Pending" : "Disabled"
    result.firmwareCommands = []
    result.firmwareBefore = [:]
    result.firmwareLatest = [:]
    result.originalDriver = q.originalTypes?.get(id) ?: ""
    result.originalDriverSpec = q.originalTypeSpecs?.get(id) ?: [:]
    result.genericDriver = q.genericDriver
    result.genericDriverSpec = q.genericDriverSpec
    result.targetDriver = resolveTargetDriverName(q, id, result.originalDriver)
    result.changedToGeneric = false
    result.cleanupCommands = []
    result.changedToTarget = false
    result.postRestoreCommands = []
    result.warnings = []
    result.error = null
    result.message = ""
    result.deviceDataBefore = summarizeRelevantDeviceData(id)

    q.currentDeviceId = id
    q = markExchangeProgress(q, "Starting device ${idx + 1}/${order.size()}: ${result.name} [${id}]")
    q.results = q.results ?: [:]
    q.results[id] = result
    state.driverExchange = q
    if (!q.dryRun) publishLiveStatus("Started ${idx + 1}/${order.size()}: ${result.name}")

    try {
        if (!result.targetDriver) {
            throw new RuntimeException("Could not resolve target driver. Original='${result.originalDriver}', specific='${q.specificTarget}'.")
        }

        if (q.dryRun) {
            String fwPlan = "skip the firmware phase"
            if (q.firmwareEnabled) {
                // Read-only: shows what the app can currently see. No refresh() probe is sent in a dry run.
                def sig = readFirmwareSignature(id)
                result.firmwareBefore = sig
                boolean atTarget = firmwareMatchesTargets(sig, firmwareSkipKeys(sig), q.firmwareTargets as List)
                result.firmwareStatus = atTarget ? "Would skip (at target)" : "Would update"
                if (atTarget && q.skipWholeCycleAtTarget) {
                    result.status = "Dry run"
                    result.phase = "done"
                    result.completedAt = nowFormatted()
                    result.completedAtMs = now()
                    result.message = "Would send refresh() to confirm the running version and, if it still matches a target (${firmwareSummary(sig)}), skip this device entirely."
                    q.results[id] = result
                    state.driverExchange = q
                    log.info "Dry run ${idx + 1}/${order.size()}: ${result.name} [${id}]: firmware ${firmwareSummary(sig)}; would skip entire cycle"
                    advanceToNextDevice(q)
                    return
                }
                fwPlan = atTarget ?
                    "skip updateFirmware because ${firmwareSummary(sig)} already matches a target version" :
                    "${q.firmwareProbe ? 'refresh() to re-read the running version, ' : ''}run updateFirmware (current: ${firmwareSummary(sig)}), wait up to ${q.firmwareMaxWaitMinutes} min for a new version"
            }
            result.status = "Dry run"
            result.phase = "done"
            result.completedAt = nowFormatted()
            result.completedAtMs = now()
            result.message = "Would ${fwPlan}; then change '${result.name}' [${id}] from '${result.originalDriver}' to '${q.genericDriver}', verify it, run ${cleanupPlanText(q)}Get Info, apply the selected Get Info verification, restore '${result.targetDriver}', verify it, then submit selected post-restore commands."
            q.results[id] = result
            state.driverExchange = q
            log.info "Dry run ${idx + 1}/${order.size()}: ${result.name} [${id}]: firmware ${firmwareSummary(result.firmwareBefore as Map)}; ${result.firmwareStatus}"
            advanceToNextDevice(q)
            return
        }

        if (q.firmwareEnabled) {
            result.message = "Starting firmware phase on the current driver '${result.originalDriver}'."
            q.results[id] = result
            state.driverExchange = q
            log.warn "Driver exchange ${idx + 1}/${order.size()}: ${result.name} [${id}] -> firmware update phase"
            scheduleExchangeStep(q, 1, "driverExchangeFirmwarePrep", "start firmware phase")
        } else {
            scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver")
        }
    } catch (Exception e) {
        failCurrentDevice(q, id, "Failed starting device: ${e.message}")
    }
}

// -----------------------------------------------------------------------------
// Firmware phase (runs on the device's current OEM driver)
// -----------------------------------------------------------------------------

def driverExchangeFirmwarePrep() {
    def q = beginExchangeHandler("driverExchangeFirmwarePrep") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in firmware prep phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        if (enableDebugLogging) log.debug "Firmware prep is waiting for an outstanding async callback."
        return
    }

    def result = getResult(q, id)
    result.phase = "firmware-prep"
    result.status = "Firmware: preparing"
    q.activeCommandPhase = "firmware"
    q.activeCommandIndex = 0
    q.fwWaitStartedAt = null
    q.fwLastProbeAt = null
    q.results[id] = result

    if (q.firmwareProbe) {
        // Make the driver re-read Basic cluster SW Build ID / date code so the baseline is the running
        // firmware rather than a stale state value from an earlier session.
        submitFirmwareCommand(q, id, result, [cmd: "refresh", args: [], argTypes: [], display: "refresh() pre-update version probe", kind: "pre-probe"])
    } else {
        state.driverExchange = q
        scheduleExchangeStep(q, 1, "driverExchangeFirmwareBaseline", "capture firmware baseline")
    }
}

def driverExchangeFirmwareBaseline() {
    def q = beginExchangeHandler("driverExchangeFirmwareBaseline") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in firmware baseline phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        if (enableDebugLogging) log.debug "Firmware baseline is waiting for an outstanding async callback."
        return
    }

    def result = getResult(q, id)
    def sig = readFirmwareSignature(id)
    result.firmwareBefore = sig
    result.firmwareLatest = sig
    q.activeCommandPhase = "firmware"
    log.info "Firmware baseline for ${result.name} [${id}]: ${firmwareSummary(sig)}"

    def targets = (q.firmwareTargets ?: []) as List
    if (targets && firmwareMatchesTargets(sig, firmwareSkipKeys(sig), targets) && q.skipWholeCycleAtTarget) {
        result.firmwareStatus = "Skipped (already at target)"
        result.status = "Skipped (at target)"
        result.phase = "done"
        result.completedAt = nowFormatted()
        result.completedAtMs = now()
        result.message = "Firmware ${firmwareSummary(sig)} already matches a target version; skipped the entire cycle (no driver exchange, Get Info, or post-restore commands)."
        log.info "${result.name} [${id}]: ${result.message}"
        q.activeCommandPhase = null
        q.activeCommandIndex = 0
        q.results[id] = result
        q.message = result.message
        state.driverExchange = q
        advanceToNextDevice(q, 5)
        return
    }
    if (targets && firmwareMatchesTargets(sig, firmwareSkipKeys(sig), targets)) {
        result.firmwareStatus = "Skipped (already at target)"
        result.message = "Firmware ${firmwareSummary(sig)} already matches a target version; skipping updateFirmware."
        log.info "${result.name} [${id}]: ${result.message}"
        q.activeCommandPhase = null
        q.activeCommandIndex = 0
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver (firmware already at target)")
        return
    }

    if (!firmwareConfirmedKeys(sig)) {
        result.warnings = (result.warnings ?: []) + ["Firmware baseline: the driver's fwVersion was not visible in /device/fullJson; completion detection will rely on Hubitat's softwareBuild Device Data (or the maximum wait)."]
    }
    result.status = "Firmware: submitting updateFirmware"
    q.results[id] = result
    submitFirmwareCommand(q, id, result, [cmd: "updateFirmware", args: [], argTypes: [], display: "updateFirmware", kind: "update"])
}

def driverExchangeFirmwareWaitStep() {
    def q = beginExchangeHandler("driverExchangeFirmwareWaitStep") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in firmware wait phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        // A refresh() probe is in flight; its callback reschedules this step.
        if (enableDebugLogging) log.debug "Firmware wait step is waiting for a probe callback."
        return
    }

    def result = getResult(q, id)
    result.phase = "firmware-update"
    long nowMs = now()
    long started = safeLong(q.fwWaitStartedAt, nowMs)
    if (!q.fwWaitStartedAt) q.fwWaitStartedAt = started
    long elapsedMs = Math.max(0L, nowMs - started)
    int elapsedMin = (elapsedMs / 60000L) as int
    int maxWaitMin = safeInt(q.firmwareMaxWaitMinutes, 30, 5, 120)
    int pollSeconds = safeInt(q.firmwarePollSeconds, 30, 10, 120)

    def before = (result.firmwareBefore ?: [:]) as Map
    def cur = readFirmwareSignature(id)
    result.firmwareLatest = cur

    def targets = (q.firmwareTargets ?: []) as List
    def confirmedKeys = firmwareConfirmedKeys(before)
    String detected = null

    if (confirmedKeys) {
        // The driver's own fwVersion/fwDate come from the switch's Basic cluster, i.e. the running image.
        def changedKeys = (confirmedKeys + ["fwDate"]).unique().findAll { firmwareFieldChanged(before, cur, it) }
        if (changedKeys) {
            detected = "switch reported a new running version (${changedKeys.collect { k -> k + ' ' + firmwareField(before, k) + ' → ' + firmwareField(cur, k) }.join(', ')})"
        } else if (targets && firmwareMatchesTargets(cur, confirmedKeys, targets)) {
            detected = "switch reports a target version (${firmwareSummary(cur)})"
        }
    } else {
        // fwVersion is not visible. Fall back to Hubitat's own softwareBuild Device Data, but only after a
        // minimum time so a value written at the start of the OTA session is not mistaken for completion.
        boolean minElapsed = elapsedMs >= safeInt(q.firmwareMinWaitMinutes, 3, 1, 30) * 60000L
        boolean platformChanged = firmwareFieldChanged(before, cur, "softwareBuild")
        boolean platformTarget = targets && firmwareMatchesTargets(cur, ["softwareBuild"], targets)
        def curConfirmedKeys = firmwareConfirmedKeys(cur)
        if (targets && curConfirmedKeys && firmwareMatchesTargets(cur, curConfirmedKeys, targets)) {
            // fwVersion became visible after a probe and already equals a target: device-confirmed.
            detected = "switch reports a target version (${firmwareSummary(cur)})"
        } else if (minElapsed && (platformChanged || platformTarget)) {
            detected = "Hubitat softwareBuild changed (${firmwareField(before, 'softwareBuild') ?: '?'} → ${firmwareField(cur, 'softwareBuild') ?: '?'})"
        }
    }

    if (detected) {
        int settle = safeInt(q.firmwarePostUpdateSettleSeconds, 90, 15, 600)
        result.firmwareStatus = "Updated"
        result.firmwareUpdateDetectedAt = nowFormatted()
        result.firmwareUpdateEndedAtMs = now()
        result.firmwareUpdateMinutes = elapsedMin
        result.phase = "firmware-settle"
        result.status = "Firmware updated"
        result.message = "Firmware update detected after ~${elapsedMin} min: ${detected}. Waiting ${settle}s for reboot/rejoin before the Type change."
        q.message = result.message
        q.results[id] = result
        state.driverExchange = q
        log.warn "${result.name} [${id}]: ${result.message}"
        scheduleExchangeStep(q, settle, "driverExchangeSetGenericPhase", "change to temporary Device driver after firmware update")
        return
    }

    if (elapsedMs >= maxWaitMin * 60000L) {
        def msg = "No new firmware version was detected within ${maxWaitMin} min (current: ${firmwareSummary(cur)}). The update may have been unavailable, failed, or still be running; continuing with the driver exchange. Get Info will show the running firmware."
        result.firmwareStatus = "No change detected"
        result.firmwareUpdateEndedAtMs = now()
        result.warnings = (result.warnings ?: []) + ["Firmware: ${msg}"]
        result.status = "Firmware wait timed out"
        result.message = msg
        q.message = msg
        q.results[id] = result
        state.driverExchange = q
        log.warn "${result.name} [${id}]: ${msg}"
        scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver after firmware timeout")
        return
    }

    long probeIntervalMs = safeInt(q.firmwareProbeIntervalMinutes, 5, 2, 30) * 60000L
    long lastProbe = safeLong(q.fwLastProbeAt, started)
    if (q.firmwareProbe && nowMs - lastProbe >= probeIntervalMs) {
        result.status = "Firmware: probing version"
        q.results[id] = result
        submitFirmwareCommand(q, id, result, [cmd: "refresh", args: [], argTypes: [], display: "refresh() version probe @${elapsedMin}m", kind: "probe"])
        return
    }

    result.status = "Firmware: waiting"
    result.message = "Waiting for firmware update: ${elapsedMin}/${maxWaitMin} min; ${firmwareSummary(cur)}."
    q.message = result.message
    q.results[id] = result
    state.driverExchange = q
    if (enableDebugLogging) log.debug "${result.name} [${id}]: ${result.message}"
    scheduleExchangeStep(q, pollSeconds, "driverExchangeFirmwareWaitStep", "poll firmware status")
}

def submitFirmwareCommand(Map q, String id, Map result, Map spec) {
    int idx = safeInt(q.activeCommandIndex, 0, 0, 999)
    q.activeCommandPhase = "firmware"
    result.message = "Submitting ${spec.display}."
    q.results[id] = result
    q = markExchangeProgress(q, result.message)
    state.driverExchange = q
    try {
        submitDeviceCommandAsync(id, spec, "firmware", idx)
    } catch (Exception e) {
        recordAsyncCommandResult(false, [
            deviceId: id,
            phase: "firmware",
            index: idx,
            kind: spec.kind?.toString(),
            display: spec.display?.toString(),
            cmd: spec.cmd?.toString()
        ], "Async submission failed: ${e.message}", null)
    }
}

def handleFirmwareCommandResult(Map q, Map result, Map pending, boolean success, String errorText) {
    def id = result.id?.toString() ?: q.currentDeviceId?.toString()
    def display = pending?.display?.toString() ?: pending?.cmd?.toString() ?: "command"
    String kind = pending?.kind?.toString() ?: ""
    int probeSettle = safeInt(q.firmwareProbeSettleSeconds, 20, 5, 120)

    result.firmwareCommands = (result.firmwareCommands ?: []) + ["${display}${success ? '' : ' (failed)'}"]

    switch (kind) {
        case "pre-probe":
            if (!success) {
                result.warnings = (result.warnings ?: []) + ["Firmware: ${display} failed (${errorText}); the baseline may be stale."]
                log.warn "${result.name} [${id}]: ${display} failed: ${errorText}"
            }
            result.message = "${display} ${success ? 'accepted' : 'failed'}; waiting ${probeSettle}s for the switch to answer, then capturing the firmware baseline."
            q.message = result.message
            q.results[id] = result
            state.driverExchange = q
            scheduleExchangeStep(q, probeSettle, "driverExchangeFirmwareBaseline", "capture firmware baseline")
            return

        case "update":
            if (!success) {
                def msg = "updateFirmware was rejected: ${errorText}"
                result.firmwareStatus = "Command failed"
                if (q.continueIfFirmwareCommandFails) {
                    result.warnings = (result.warnings ?: []) + ["Firmware: ${msg}. Continuing with the driver exchange."]
                    result.message = "${msg}. Continuing with the driver exchange."
                    q.activeCommandPhase = null
                    q.activeCommandIndex = 0
                    q.results[id] = result
                    state.driverExchange = q
                    log.warn "${result.name} [${id}]: ${result.message}"
                    scheduleExchangeStep(q, 1, "driverExchangeSetGenericPhase", "change to temporary Device driver after firmware command failure")
                } else {
                    q.results[id] = result
                    state.driverExchange = q
                    failCurrentDevice(q, id, "${msg}. The device is still on its original driver.")
                }
                return
            }
            q.fwWaitStartedAt = now()
            q.fwLastProbeAt = now()
            result.phase = "firmware-update"
            result.status = "Firmware: waiting"
            result.firmwareStatus = "Update requested"
            result.firmwareUpdateRequestedAt = nowFormatted()
            result.firmwareUpdateRequestedAtMs = now()
            result.message = "updateFirmware accepted. Waiting up to ${q.firmwareMaxWaitMinutes} min for a new version" + (q.firmwareProbe ? "; refresh() probe every ${q.firmwareProbeIntervalMinutes} min." : " (probing disabled).")
            q.message = result.message
            q.results[id] = result
            state.driverExchange = q
            log.warn "${result.name} [${id}]: ${result.message}"
            scheduleExchangeStep(q, safeInt(q.firmwarePollSeconds, 30, 10, 120), "driverExchangeFirmwareWaitStep", "poll firmware status")
            return

        default:
            // In-wait probe. A failed probe is only a warning; the wait continues.
            q.fwLastProbeAt = now()
            if (!success) {
                result.warnings = (result.warnings ?: []) + ["Firmware: ${display} failed (${errorText})."]
                log.warn "${result.name} [${id}]: ${display} failed: ${errorText}"
            }
            result.message = "${display} ${success ? 'accepted' : 'failed'}; checking the reported version in ${probeSettle}s."
            q.message = result.message
            q.results[id] = result
            state.driverExchange = q
            scheduleExchangeStep(q, probeSettle, "driverExchangeFirmwareWaitStep", "check firmware after probe")
            return
    }
}

// -----------------------------------------------------------------------------
// Driver exchange phases
// -----------------------------------------------------------------------------

def driverExchangeSetGenericPhase() {
    def q = beginExchangeHandler("driverExchangeSetGenericPhase") ?: [:]
    if (!q.running) return
    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in set-generic phase.")
        return
    }
    if (currentPendingDeviceCommand()) {
        if (enableDebugLogging) log.debug "Set-generic phase is waiting for an outstanding async callback."
        return
    }

    def result = getResult(q, id)
    q.activeCommandPhase = null
    q.activeCommandIndex = 0
    result.phase = "set-generic"
    // Re-capture after the firmware phase so Get Info "changed" verification compares against
    // post-update Device Data instead of being satisfied by the firmware update itself.
    result.deviceDataBefore = summarizeRelevantDeviceData(id, true)
    int pos = safeInt(q.index, 0, 0, 99999) + 1
    int total = (q.order ?: []).size()

    try {
        log.warn "Driver exchange ${pos}/${total}: ${result.name} [${id}] -> '${q.genericDriver}'"
        def saveInfo = changeDeviceDriverById(id, result.name, q.deviceFallbacks?.get(id) ?: [:], q.genericDriver, q.genericDriverSpec, q.updatePath)
        result.changedToGeneric = true
        result.genericSave = saveInfo
        result.status = "Generic driver posted"
        result.message = "Waiting ${q.saveSettleSeconds}s, then verifying the actual Type before Get Info."
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, safeInt(q.saveSettleSeconds, 5, 2, 120), "driverExchangeCleanupPhase", "verify temporary Device driver before Get Info")
    } catch (Exception e) {
        failCurrentDevice(q, id, "Failed setting generic driver: ${e.message}")
    }
}

def driverExchangeCleanupPhase() {
    def q = beginExchangeHandler("driverExchangeCleanupPhase") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in cleanup phase.")
        return
    }

    def result = getResult(q, id)
    result.phase = "verify-generic-and-cleanup"

    try {
        result.genericVerifiedSpec = verifyCurrentDriverSpec(id, q.genericDriverSpec ?: result.genericDriverSpec, "temporary Device driver")
        fetchDeviceDetailHtml(id, "temporary Device driver", true)
        result.status = "Generic driver verified"
        result.cleanupCommands = []
        result.cleanupSkipped = []
        result.cleanupErrors = []

        q.activeCommandPhase = "cleanup"
        q.activeCommandIndex = 0
        q.fingerprintVerifyStartedAt = null
        q.fingerprintGetInfoAttempts = 0
        q.activeCommandQueue = buildCleanupCommandQueue(q)
        q.message = q.activeCommandQueue ?
            "Temporary Device Type verified. Running ${q.activeCommandQueue.size() > 1 ? (q.activeCommandQueue.size() - 1) + ' cleanup command(s), then ' : ''}Get Info through the asynchronous JSON loopback command route." :
            "Temporary Device Type verified. No Get Info command queued; restoring the target driver."
        result.message = q.message
        q.results[id] = result
        state.driverExchange = q

        if (q.activeCommandQueue) {
            scheduleExchangeStep(q, 1, "driverExchangeCleanupCommandStep", "run cleanup command 1/${q.activeCommandQueue.size()}")
        } else {
            scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
        }
    } catch (Exception e) {
        failCurrentDevice(q, id, "Get Info blocked because the temporary Type could not be verified: ${e.message}")
    }
}

def driverExchangeCleanupCommandStep() {
    def q = beginExchangeHandler("driverExchangeCleanupCommandStep") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in cleanup command phase.")
        return
    }

    def result = getResult(q, id)
    def queue = q.activeCommandQueue ?: []
    int idx = safeInt(q.activeCommandIndex, 0, 0, 999)

    if (idx >= queue.size()) {
        result.status = (result.cleanupErrors ?: []) ? "Get Info completed with errors" : "Checking Get Info result"

        // Read fresh fullJson and fetch the Device Detail HTML as a supplemental source.
        // This server-side GET does not execute the browser page's JavaScript.
        result.deviceDataAfterGetInfo = readRelevantDeviceDataFresh(id)
        String verifyMode = (q.getInfoVerificationMode ?: "accepted").toString()
        boolean dataChanged = relevantDeviceDataChanged(result.deviceDataBefore as Map, result.deviceDataAfterGetInfo as Map)
        def inClusters = relevantDeviceDataValue(result.deviceDataAfterGetInfo as Map, "inClusters")

        boolean verified = false
        String verifyDescription
        switch (verifyMode) {
            case "changed":
                // A device already on current firmware re-reports identical values, so "no change" is
                // normal there. Also accept Device Data that agrees with the version the switch reported.
                def fwSig = readFirmwareSignature(id)
                def swBuild = firmwareField(fwSig, "softwareBuild")
                // If cleanup deleted the driver's state, fall back to the version captured in the firmware phase.
                def fwVer = firmwareField(fwSig, "fwVersion") ?: firmwareField(fwSig, "firmwareVersion") ?:
                    firmwareField(result.firmwareLatest as Map, "fwVersion") ?: firmwareField(result.firmwareBefore as Map, "fwVersion")
                boolean fwConsistent = swBuild != null && fwVer != null && normalizeFirmwareValue(swBuild) == normalizeFirmwareValue(fwVer)
                verified = dataChanged || fwConsistent
                if (!dataChanged && fwConsistent) {
                    log.info "Get Info verification for ${result.name} [${id}]: no Device Data change, but softwareBuild=${swBuild} matches the switch-reported fwVersion=${fwVer}; accepting."
                }
                verifyDescription = "a relevant Device Data change, or softwareBuild matching the switch-reported fwVersion"
                break
            case "inClusters":
                verified = inClusters != null
                verifyDescription = "In Clusters"
                break
            default:
                // Generic mode: an HTTP success is sufficient. A visible data change is
                // useful corroboration but is not universally possible or required.
                verified = dataChanged || inClusters != null
                verifyDescription = "a visible Device Data change"
                break
        }

        if (verified) {
            log.info "Get Info verification for ${result.name} [${id}] (${verifyMode}) succeeded; Device Data=${result.deviceDataAfterGetInfo}"
            q.fingerprintVerifyStartedAt = null
            result.getInfoVerified = true
            result.getInfoVerificationMode = verifyMode
            result.message = "Get Info phase finished. Restoring target driver '${result.targetDriver}'."
            q.results[id] = result
            q.activeCommandQueue = []
            q.activeCommandIndex = 0
            q.activeCommandPhase = null
            q.message = result.message
            state.driverExchange = q
            scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
            return
        }

        long started = safeLong(q.fingerprintVerifyStartedAt, now())
        long elapsedMs = Math.max(0L, now() - started)
        int timeoutSeconds = safeInt(q.getInfoSettleSeconds, 15, 3, 120)
        int pollSeconds = safeInt(q.getInfoPollSeconds, 2, 1, 15)
        int attempts = safeInt(q.fingerprintGetInfoAttempts, 1, 1, 5)
        int maxAttempts = safeInt(q.getInfoMaxAttempts, 2, 1, 5)

        if (elapsedMs < timeoutSeconds * 1000L) {
            int elapsedSeconds = Math.max(0, (elapsedMs / 1000L) as int)
            q.message = "Get Info attempt ${attempts}/${maxAttempts}: waiting for ${verifyDescription} (${elapsedSeconds}/${timeoutSeconds}s)."
            q.results[id] = result
            state.driverExchange = q
            if (enableDebugLogging) log.debug q.message
            scheduleExchangeStep(q, pollSeconds, "driverExchangeCleanupCommandStep", "poll Get Info verification")
            return
        }

        // The generic mode deliberately does not turn device-specific fingerprint fields
        // into a failure. Some Zigbee devices omit Out Clusters, and fullJson may not expose
        // every field displayed by every Device Detail implementation.
        if (verifyMode == "accepted") {
            def msg = "Get Info returned HTTP success, but no relevant Device Data change was visible through the internal data endpoints after ${timeoutSeconds}s. Continuing because generic verification does not require device-specific fingerprint fields."
            result.warnings = (result.warnings ?: []) + [msg]
            result.getInfoVerified = false
            result.getInfoVerificationMode = verifyMode
            log.warn "${result.name} [${id}]: ${msg}"
            result.message = "Get Info phase finished with a verification warning. Restoring target driver '${result.targetDriver}'."
            q.results[id] = result
            q.activeCommandQueue = []
            q.activeCommandIndex = 0
            q.activeCommandPhase = null
            q.fingerprintVerifyStartedAt = null
            q.message = result.message
            state.driverExchange = q
            scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
            return
        }

        if (attempts < maxAttempts) {
            q.fingerprintVerifyStartedAt = null
            // Get Info is the final queue entry. Re-run only that command; do not repeat deletions.
            q.activeCommandIndex = Math.max(0, queue.size() - 1)
            q.message = "Get Info attempt ${attempts}/${maxAttempts} did not produce ${verifyDescription}; retrying Get Info."
            q.results[id] = result
            state.driverExchange = q
            log.warn q.message
            scheduleExchangeStep(q, 1, "driverExchangeCleanupCommandStep", "continue cleanup queue")
            return
        }

        def msg = "Get Info returned HTTP success on ${attempts} attempt(s), but strict verification did not find ${verifyDescription} after ${timeoutSeconds}s per attempt."
        result.cleanupErrors = result.cleanupErrors ?: []
        result.cleanupErrors << [command: "getInfo verification", error: msg]
        result.warnings = (result.warnings ?: []) + ["Get Info warning: verification: ${msg}"]
        log.warn "Get Info verification failed for ${result.name} [${id}]: ${msg} Restoring the original driver for safety."

        result.message = "Get Info phase finished. Restoring target driver '${result.targetDriver}'."
        q.results[id] = result
        q.activeCommandQueue = []
        q.activeCommandIndex = 0
        q.activeCommandPhase = null
        q.fingerprintVerifyStartedAt = null
        q.message = result.message
        state.driverExchange = q
        scheduleExchangeStep(q, 1, "driverExchangeRestorePhase", "restore target driver")
        return
    }

    def pendingCommand = currentPendingDeviceCommand()
    if (pendingCommand) {
        if (enableDebugLogging) log.debug "Cleanup command step is waiting for async callback token=${pendingCommand.token}."
        return
    }

    def spec = queue[idx] ?: [:]
    result.status = spec.cmd?.toString() == "getInfo" ? "Running Get Info" : "Running cleanup"
    result.message = "Submitting Get Info command ${idx + 1}/${queue.size()}: ${spec.display ?: spec.cmd}."
    q.results[id] = result
    q = markExchangeProgress(q, result.message)
    state.driverExchange = q
    try {
        submitDeviceCommandAsync(id, spec, "cleanup", idx)
    } catch (Exception e) {
        recordAsyncCommandResult(false, [
            deviceId: id,
            phase: "cleanup",
            index: idx,
            display: spec.display?.toString(),
            cmd: spec.cmd?.toString()
        ], "Async submission failed: ${e.message}", null)
    }
}

def driverExchangeRestorePhase() {
    def q = beginExchangeHandler("driverExchangeRestorePhase") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in restore phase.")
        return
    }

    def result = getResult(q, id)
    result.phase = "restore-target"

    try {
        if (!result.targetDriver) throw new RuntimeException("No target driver name.")

        log.warn "Restoring ${result.name} [${id}] -> '${result.targetDriver}'"
        def targetSpec = resolveTargetDriverSpec(q, id, result.targetDriver, result.originalDriverSpec)
        if (!targetSpec?.id) throw new RuntimeException("Could not resolve target driver '${result.targetDriver}' to a deviceTypeId.")
        def saveInfo = changeDeviceDriverById(id, result.name, q.deviceFallbacks?.get(id) ?: [:], result.targetDriver, targetSpec, q.updatePath)
        result.targetDriverSpec = targetSpec
        result.changedToTarget = true
        result.targetSave = saveInfo
        result.status = "Target driver posted"
        result.message = "Waiting ${q.saveSettleSeconds}s, then verifying the actual restored Type before commands."
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, safeInt(q.saveSettleSeconds, 5, 2, 120), "driverExchangePostRestorePhase", "verify restored target driver")
    } catch (Exception e) {
        failCurrentDevice(q, id, "Failed restoring target driver: ${e.message}")
    }
}

def driverExchangePostRestorePhase() {
    def q = beginExchangeHandler("driverExchangePostRestorePhase") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in post-restore phase.")
        return
    }

    def result = getResult(q, id)
    result.phase = "verify-target-and-post-restore"

    try {
        result.targetVerifiedSpec = verifyCurrentDriverSpec(id, result.targetDriverSpec, "restored target driver")
        fetchDeviceDetailHtml(id, "restored target driver", true)
        result.status = "Target driver verified"
        result.postRestoreCommands = []
        result.postRestoreSkipped = []
        result.postRestoreErrors = []

        q.activeCommandPhase = "post-restore"
        q.activeCommandIndex = 0
        q.activeCommandQueue = buildPostRestoreCommandQueue(q)
        q.message = q.activeCommandQueue ?
            "Restored Type verified. Running ${q.activeCommandQueue.size()} post-restore command(s) through the asynchronous JSON loopback command route." :
            "Restored Type verified. No post-restore commands selected."
        result.message = q.message
        q.results[id] = result
        state.driverExchange = q

        if (q.activeCommandQueue) {
            scheduleExchangeStep(q, 1, "driverExchangePostCommandStep", "run post-restore command 1/${q.activeCommandQueue.size()}")
        } else {
            scheduleExchangeStep(q, 1, "driverExchangeFinalizeDevice", "finalize current device")
        }
    } catch (Exception e) {
        failCurrentDevice(q, id, "Post-restore blocked because the restored Type could not be verified: ${e.message}")
    }
}

def driverExchangePostCommandStep() {
    def q = beginExchangeHandler("driverExchangePostCommandStep") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in post-restore command phase.")
        return
    }

    def result = getResult(q, id)
    def queue = q.activeCommandQueue ?: []
    int idx = safeInt(q.activeCommandIndex, 0, 0, 999)

    if (idx >= queue.size()) {
        q.activeCommandQueue = []
        q.activeCommandIndex = 0
        q.activeCommandPhase = null
        result.status = (result.postRestoreErrors ?: []) ? "Post-restore completed with errors" : "Waiting for Zigbee data"
        result.message = "Post-restore command phase finished. Waiting ${q.deviceDataSettleSeconds}s for Zigbee replies and Device Data updates."
        q.results[id] = result
        q.message = result.message
        state.driverExchange = q
        scheduleExchangeStep(q, safeInt(q.deviceDataSettleSeconds, 20, 5, 180), "driverExchangeFinalizeDevice", "final Device Data settle")
        return
    }

    def pendingCommand = currentPendingDeviceCommand()
    if (pendingCommand) {
        if (enableDebugLogging) log.debug "Post-restore command step is waiting for async callback token=${pendingCommand.token}."
        return
    }

    def spec = queue[idx] ?: [:]
    result.status = "Running post-restore commands"
    result.message = "Submitting post-restore command ${idx + 1}/${queue.size()}: ${spec.display ?: spec.cmd}."
    q.results[id] = result
    q = markExchangeProgress(q, result.message)
    state.driverExchange = q
    try {
        submitDeviceCommandAsync(id, spec, "post-restore", idx)
    } catch (Exception e) {
        recordAsyncCommandResult(false, [
            deviceId: id,
            phase: "post-restore",
            index: idx,
            display: spec.display?.toString(),
            cmd: spec.cmd?.toString()
        ], "Async submission failed: ${e.message}", null)
    }
}

def driverExchangeFinalizeDevice() {
    def q = beginExchangeHandler("driverExchangeFinalizeDevice") ?: [:]
    if (!q.running) return

    def id = q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: no currentDeviceId in finalization phase.")
        return
    }

    def result = getResult(q, id)
    result.deviceDataAfter = summarizeRelevantDeviceData(id)
    if (enableDebugLogging) {
        log.debug "Device Data summary before for ${result.name} [${id}]: ${result.deviceDataBefore ?: '[not exposed by fullJson]'}"
        log.debug "Device Data summary after for ${result.name} [${id}]: ${result.deviceDataAfter ?: '[not exposed by fullJson]'}"
    }

    def cleanupErrors = result.cleanupErrors ?: []
    def postErrors = result.postRestoreErrors ?: []
    if (cleanupErrors) {
        def failedNames = cleanupErrors.collect { it.command }
        failCurrentDevice(q, id, "Original driver was restored and verified, but a cleanup/Get Info step or its verification failed: ${failedNames.join(', ')}")
        return
    }

    result.status = "Completed"
    result.phase = "done"
    result.completedAt = nowFormatted()
    result.completedAtMs = now()
    if (postErrors) {
        def warnedNames = postErrors.collect { it.command }
        result.message = "Completed with post-restore warnings: the firmware phase, driver exchange, Get Info, and original-driver restoration succeeded, but these optional post-restore commands failed: ${warnedNames.join(', ')}"
        log.warn result.message
    } else {
        result.message = result.getInfoVerified == true ? "Completed: both Type changes and every selected command succeeded, with Get Info corroborated by the selected verification mode." : "Completed with warning: both Type changes and every selected command succeeded, but Get Info produced no Device Data change visible through the internal verification endpoints."
    }
    if (q.firmwareEnabled) {
        def fwNow = readFirmwareSignature(id)
        result.firmwareAfter = fwNow
        result.message = "Firmware: ${result.firmwareStatus ?: 'n/a'} (now ${firmwareSummary(fwNow)}). " + result.message
    }
    q.results[id] = result
    q.message = result.message
    state.driverExchange = q
    advanceToNextDevice(q)
}

def advanceToNextDevice(q, Integer delayOverride = null) {
    q = q ?: (state.driverExchange ?: [:])
    int idx = safeInt(q.index, 0, 0, 99999)
    q.index = idx + 1
    q.currentDeviceId = null
    q.activeCommandQueue = []
    q.activeCommandIndex = 0
    q.activeCommandPhase = null
    q.pendingCommand = null
    clearPendingDeviceCommand()
    q = markExchangeProgress(q, "Advanced beyond device ${idx + 1}")
    state.driverExchange = q

    if (q.index >= (q.order ?: []).size()) {
        finishDriverExchangeQueue(q)
    } else {
        def doneResult = q.results?.get(q.order[idx]?.toString()) ?: [:]
        if (!q.dryRun) publishLiveStatus("${doneResult.status ?: 'Finished'} ${idx + 1}/${(q.order ?: []).size()}: ${doneResult.name ?: ''}")
        scheduleExchangeStep(q, delayOverride != null ? Math.max(1, delayOverride) : safeInt(q.betweenDeviceSeconds, 20, 5, 600), "driverExchangeNextDevice", "start next device")
    }
}

def failCurrentDevice(q, id, message) {
    q = q ?: (state.driverExchange ?: [:])
    id = id?.toString() ?: q.currentDeviceId?.toString()

    if (id) {
        def result = getResult(q, id)
        result.status = "Failed"
        result.phase = result.phase ?: "failed"
        result.error = message
        result.message = message
        result.completedAt = nowFormatted()
        result.completedAtMs = now()
        q.results = q.results ?: [:]
        q.results[id] = result
    }

    log.error message

    if (q.stopOnFirstFailure != false) {
        q.running = false
        q.completed = false
        q.cancelled = false
        q.completedAt = nowFormatted()
        q.message = "Stopped on first failure: ${message}"
        state.driverExchange = q
        unscheduleAllExchangeHandlers()
        clearPendingDeviceCommand()
        publishLiveStatus("Stopped on failure")
    } else {
        advanceToNextDevice(q)
    }
}

def finishDriverExchangeQueue(q = null) {
    q = q ?: (state.driverExchange ?: [:])
    unschedule("driverExchangeWatchdog")
    unschedule("deviceCommandTimeout")
    clearPendingDeviceCommand()
    q.running = false
    q.completed = true
    q.cancelled = false
    q.completedAt = nowFormatted()
    q.completedAtMs = now()

    def results = q.results ?: [:]
    int completed = results.values().count { (it.status ?: "") == "Completed" || (it.status ?: "") == "Dry run" }
    int failed = results.values().count { (it.status ?: "") == "Failed" }
    int warned = results.values().count { (it.warnings ?: []).size() > 0 }
    int fwUpdated = results.values().count { (it.firmwareStatus ?: "") == "Updated" }
    int fwSkipped = results.values().count { (it.firmwareStatus ?: "").toString().startsWith("Skipped") || (it.firmwareStatus ?: "") == "Would skip (at target)" }
    int fwNoChange = results.values().count { (it.firmwareStatus ?: "") == "No change detected" }
    int skippedWhole = results.values().count { (it.status ?: "") == "Skipped (at target)" }
    String fwText = q.firmwareEnabled ? " Firmware: updated ${fwUpdated}, ${q.dryRun ? 'would skip' : 'skipped'} ${fwSkipped}, no change detected ${fwNoChange}." : ""

    q.message = q.dryRun ?
        "Dry run complete. Devices inspected: ${completed}/${safeInt(q.total, 0)}; failures: ${failed}; warnings: ${warned}.${fwText}" :
        "Driver exchange complete. Completed: ${completed}/${safeInt(q.total, 0)}; skipped at target: ${skippedWhole}; failures: ${failed}; warnings: ${warned}.${fwText} Elapsed: ${formatDuration(safeLong(q.completedAtMs, now()) - safeLong(q.startedAtMs, now()))}."

    state.driverExchange = q
    log.warn q.message
    publishLiveStatus(q.dryRun ? "Dry run complete" : "Queue complete")
}

// -----------------------------------------------------------------------------
// Driver change internals
// -----------------------------------------------------------------------------

/*
 * v1.06 note:
 * The visible Device Detail page can be Vue/JSON-backed and may not contain a
 * scrapeable old-style <form>. For that reason this version uses the known
 * internal update pattern:
 *   GET  /device/fullJson/[id]
 *   POST /device/update with form fields including deviceTypeId and
 *        deviceTypeReadableType.
 * These endpoints are unsupported and may change with Hubitat firmware.
 */

def changeDeviceDriverById(String deviceId, String deviceName, Map fallback, String targetDriverDisplayName, Map driverSpec = null, String updatePath = null) {
    if (!deviceId) throw new RuntimeException("No device ID supplied.")
    def target = targetDriverDisplayName?.trim()
    if (!target) throw new RuntimeException("No target driver name supplied.")

    def spec = driverSpec ?: findDriverTypeByName(target)
    if (!spec?.id) {
        throw new RuntimeException("Could not resolve driver '${target}' to a deviceTypeId. ${driverCatalogSummaryForLog(target)}")
    }

    spec = normalizeDriverSpec(spec)
    def body = buildDeviceUpdateBody(deviceId, fallback ?: [:], spec)
    def path = normalizePath(updatePath ?: deviceUpdatePath ?: "/device/update")

    if (logDriverCatalogDebug || enableDebugLogging) {
        log.debug "Posting driver change for ${deviceName ?: deviceId} [${deviceId}] to '${target}' using deviceTypeId=${spec.id}, readableType=${spec.readableType}, matchedName='${spec.name}', path=${path}"
        log.debug "Device update body keys: ${body.keySet().sort().join(', ')}"
    }

    def resp = hubInternalPostForm(path, body, 60)
    assertSuccessfulInternalResponse(resp, "Type update for ${deviceName ?: deviceId} to '${target}'")
    return [
        method: "device-update",
        path: path,
        deviceTypeId: spec.id,
        deviceTypeReadableType: spec.readableType,
        matchedName: spec.name ?: target,
        status: resp?.status,
        responsePreview: resp?.data?.toString()?.take(200)
    ]
}

def resolveGenericDriverSpec(String genericName) {
    def overrideId = genericDeviceTypeIdOverride?.toString()?.trim()
    def overrideReadable = genericDeviceTypeReadableTypeOverride?.toString()?.trim()
    if (overrideId) {
        return normalizeDriverSpec([
            id: overrideId,
            readableType: overrideReadable ?: null,
            name: genericName ?: "Device",
            source: "manual override"
        ])
    }
    return findDriverTypeByName(genericName ?: "Device", "System")
}


def resolveTargetDriverName(q, String id, String originalName) {
    def mode = q?.targetMode ?: "original"
    if (mode == "specific") {
        return q?.specificTarget?.toString()?.trim()
    }

    // In original-restore mode, keep the captured display name for status/dry-run text.
    // The actual restore phase prefers the captured original deviceTypeId via
    // resolveTargetDriverSpec(...), which is more reliable than matching this string.
    return originalName?.toString()?.trim()
}

def resolveTargetDriverSpec(q, String id, String targetName, Map originalSpec = null) {
    if ((q?.targetMode ?: "original") == "original" && originalSpec?.id) {
        return normalizeDriverSpec(originalSpec)
    }

    def overrideId = targetDeviceTypeIdOverride?.toString()?.trim()
    def overrideReadable = targetDeviceTypeReadableTypeOverride?.toString()?.trim()
    if (overrideId) {
        return normalizeDriverSpec([
            id: overrideId,
            readableType: overrideReadable ?: null,
            name: targetName,
            source: "manual override"
        ])
    }

    // For restoreMode=original, this is a fallback if fullJson did not expose the
    // original deviceTypeId. For restoreMode=specific, it resolves the user-entered name.
    return findDriverTypeByName(targetName, null)
}

def normalizeDriverSpec(Map spec) {
    if (!spec) return [:]
    def readable = spec.readableType?.toString()?.trim()
    if (!readable) readable = inferReadableTypeFromSource(spec.source)
    return [
        id: spec.id?.toString()?.trim(),
        readableType: readable,
        name: spec.name?.toString()?.trim(),
        source: spec.source?.toString()?.trim()
    ]
}

def inferReadableTypeFromSource(source) {
    def src = source?.toString()?.toLowerCase() ?: ""
    if (src.contains("userdevicetypes") || src.contains("user")) return "User"
    return "System"
}

def buildDeviceUpdateBody(String deviceId, Map fallback, Map driverSpec) {
    def full = getDeviceFullJsonMap(deviceId)
    def d = extractDeviceNode(full)

    def body = [:]
    body["id"] = deviceId
    body["version"] = formValue(pickValue(full, d, ["version"], "0"))
    body["name"] = formValue(pickValue(full, d, ["name"], fallback?.name ?: fallback?.label ?: deviceId))
    body["label"] = formValue(pickValue(full, d, ["label"], fallback?.label ?: ""))
    body["zigbeeId"] = formValue(pickValue(full, d, ["zigbeeId", "zigbeeID", "zigbee.id"], ""))
    body["maxEvents"] = formValue(pickValue(full, d, ["maxEvents", "eventHistorySize", "eventsMax", "eventHistoryLimit"], ""))
    body["maxStates"] = formValue(pickValue(full, d, ["maxStates", "stateHistorySize", "statesMax", "stateHistoryLimit"], ""))
    body["spammyThreshold"] = formValue(pickValue(full, d, ["spammyThreshold", "tooManyEventsThreshold"], ""))
    body["deviceNetworkId"] = formValue(pickValue(full, d, ["deviceNetworkId", "dni"], fallback?.deviceNetworkId ?: ""))
    body["deviceTypeId"] = driverSpec.id.toString()
    body["deviceTypeReadableType"] = (driverSpec.readableType ?: "System").toString()
    body["roomId"] = formValue(pickValue(full, d, ["roomId", "room.id"], "0"))
    body["meshEnabled"] = formValue(pickValue(full, d, ["meshEnabled", "hubMeshEnabled"], "false"))
    body["retryEnabled"] = formValue(pickValue(full, d, ["retryEnabled", "commandRetryEnabled"], "false"))
    body["meshFullSync"] = checkboxValue(pickValue(full, d, ["meshFullSync"], "false"))
    body["homeKitEnabled"] = formValue(pickValue(full, d, ["homeKitEnabled"], "false"))
    body["locationId"] = formValue(pickValue(full, d, ["locationId", "location.id"], ""))
    body["hubId"] = formValue(pickValue(full, d, ["hubId", "hub.id"], ""))
    body["groupId"] = formValue(pickValue(full, d, ["groupId", "group.id"], "0"))
    body["dashboardIds"] = formValue(pickValue(full, d, ["dashboardIds", "dashboards", "dashboardId"], ""))
    body["tags"] = formValue(pickValue(full, d, ["tags"], ""))
    body["defaultIcon"] = formValue(pickValue(full, d, ["defaultIcon", "icon"], ""))
    body["notes"] = formValue(pickValue(full, d, ["notes", "note"], ""))
    body["controllerType"] = formValue(pickValue(full, d, ["controllerType"], ""))

    def missing = ["id", "version", "deviceNetworkId", "deviceTypeId"].findAll { !body[it]?.toString() }
    if (missing) {
        throw new RuntimeException("Cannot build /device/update body; missing required field(s): ${missing.join(', ')}")
    }

    def softMissing = ["locationId", "hubId"].findAll { !body[it]?.toString() }
    if (softMissing && (enableDebugLogging || logDriverCatalogDebug)) {
        log.warn "Device update body missing optional-but-expected field(s): ${softMissing.join(', ')} for ${deviceId}"
    }

    return body
}

def getDeviceFullJsonMap(String deviceId, boolean bypassCache = false) {
    def query = bypassCache ? ["_": now().toString()] : null
    def raw = hubInternalGet("/device/fullJson/${deviceId}", query, 60)
    if (!raw) throw new RuntimeException("Empty /device/fullJson/${deviceId} response.")
    def parsed = new JsonSlurper().parseText(raw)
    if (!(parsed instanceof Map)) throw new RuntimeException("/device/fullJson/${deviceId} did not return a JSON object.")
    return parsed
}

def extractDeviceNode(Map full) {
    if (!full) return [:]
    def d = full.device
    if (d instanceof Map) return d
    return full
}

def detectCurrentDriverSpec(device) {
    if (!device) return null
    return detectCurrentDriverSpecById(device.id?.toString(), device)
}

def detectCurrentDriverSpecById(String deviceId, deviceFallback = null) {
    if (!deviceId) return null

    try {
        def full = getDeviceFullJsonMap(deviceId)
        def d = extractDeviceNode(full)
        def id = pickValue(full, d, ["deviceTypeId", "typeId", "driverTypeId"], null)
        def readable = pickValue(full, d, ["deviceTypeReadableType", "typeReadableType", "readableType"], null)
        def name = pickValue(full, d, ["deviceTypeName", "typeName", "driverName", "driver", "type", "deviceType.name", "deviceType"], null)
        if (!name) name = findCurrentDriverFromEditHtmlSafeById(deviceId)
        if (id || name) {
            return normalizeDriverSpec([id: id, readableType: readable, name: name, source: "fullJson"])
        }
    } catch (Exception e) {
        if (enableDebugLogging || logDriverCatalogDebug) log.debug "detectCurrentDriverSpecById failed for ${deviceId}: ${e.message}"
    }

    def fallbackName = deviceFallback ? detectCurrentDriverName(deviceFallback) : findCurrentDriverFromEditHtmlSafeById(deviceId)
    return fallbackName ? [id: null, readableType: null, name: fallbackName, source: "fallback"] : null
}

def verifyCurrentDriverSpec(String deviceId, Map expectedSpec, String phaseLabel) {
    def expected = normalizeDriverSpec(expectedSpec ?: [:])
    if (!expected?.id) throw new RuntimeException("No expected deviceTypeId is available for ${phaseLabel}.")

    def actual = detectCurrentDriverSpecById(deviceId)
    if (!actual?.id) throw new RuntimeException("Could not read the actual deviceTypeId for ${phaseLabel}.")

    if (actual.id.toString() != expected.id.toString()) {
        throw new RuntimeException("Type verification failed for ${phaseLabel}: expected id=${expected.id} (${expected.name ?: '?'}/${expected.readableType ?: '?'}), actual id=${actual.id} (${actual.name ?: '?'}/${actual.readableType ?: '?'}).")
    }
    if (expected.readableType && actual.readableType && !actual.readableType.equalsIgnoreCase(expected.readableType)) {
        throw new RuntimeException("Readable-Type verification failed for ${phaseLabel}: expected ${expected.readableType}, actual ${actual.readableType}.")
    }

    log.info "Verified ${phaseLabel} for device ${deviceId}: id=${actual.id}, readableType=${actual.readableType}, name='${actual.name}'"
    return actual
}

def detectCurrentDriverName(device) {
    if (!device) return null
    for (String propertyName in ["typeName", "deviceTypeName"]) {
        try {
            def value = device."${propertyName}"
            if (value?.toString()?.trim()) return value.toString().trim()
        } catch (Exception ignored) {
        }
    }
    try {
        def value = device.getTypeName()
        if (value?.toString()?.trim()) return value.toString().trim()
    } catch (Exception ignored) {
    }
    return findCurrentDriverFromEditHtmlSafeById(device.id?.toString())
}

def findCurrentDriverFromEditHtmlSafe(device) {
    return findCurrentDriverFromEditHtmlSafeById(device?.id?.toString())
}

def findCurrentDriverFromEditHtmlSafeById(String deviceId) {
    if (!deviceId) return null
    try {
        def html = hubInternalGet("/device/edit/${deviceId}", null, 30)
        return findCurrentDriverFromEditHtml(html)
    } catch (Exception ignored) {
        return null
    }
}

def fetchDeviceDetailHtml(String deviceId, String reason = "driver change", boolean logSuccess = false) {
    if (!deviceId) return ""
    try {
        def html = hubInternalGet("/device/edit/${deviceId}", ["_": now().toString()], 60)
        if (!html) throw new RuntimeException("empty response")
        if (logSuccess || enableDebugLogging) {
            log.info "Fetched Device Detail HTML for device ${deviceId} after ${reason}; response length=${html.size()}."
        }
        return html
    } catch (Exception e) {
        log.warn "Could not fetch Device Detail HTML for device ${deviceId} after ${reason}: ${e.message}"
        return ""
    }
}

def readRelevantDeviceDataFresh(String deviceId) {
    def out = summarizeRelevantDeviceData(deviceId, true) ?: [:]
    def html = fetchDeviceDetailHtml(deviceId, "Get Info verification poll", false)
    if (html) collectRelevantDeviceDataFromHtml(html, out)
    return out
}

def collectRelevantDeviceDataFromHtml(String html, Map out) {
    if (!html || out == null) return

    // Capture JSON-like key/value pairs that may be embedded in the Device Detail page.
    def jsonMatcher = (html =~ /(?is)["'](application|endpointId|profileId|firmwareMT|manufacturer|model|softwareBuild|softwareBuildId|inClusters|outClusters)["']\s*:\s*["']([^"']*)["']/)
    while (jsonMatcher.find()) {
        def key = canonicalRelevantDeviceDataKey(jsonMatcher.group(1))
        def value = htmlUnescape(jsonMatcher.group(2)?.toString() ?: "").trim()
        if (key && value) out[key] = value
    }

    // Capture simple table-like label/value rows from older Device Detail renderings.
    def rowMatcher = (html =~ /(?is)>\s*(Application|Endpoint Id|Profile Id|Firmware MT|Manufacturer|Model|Software Build|In Clusters|Out Clusters)\s*<[^>]*>.*?<[^>]+>\s*([^<]{1,500})\s*</)
    while (rowMatcher.find()) {
        def key = canonicalRelevantDeviceDataKey(rowMatcher.group(1))
        def value = htmlUnescape(stripTags(rowMatcher.group(2)?.toString() ?: "")).trim()
        if (key && value) out[key] = value
    }
}

def canonicalRelevantDeviceDataKey(String key) {
    def n = key?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") ?: ""
    def aliases = [
        application: "application",
        endpointid: "endpointId",
        profileid: "profileId",
        firmwaremt: "firmwareMT",
        manufacturer: "manufacturer",
        model: "model",
        softwarebuild: "softwareBuild",
        softwarebuildid: "softwareBuild",
        inclusters: "inClusters",
        outclusters: "outClusters"
    ]
    return aliases[n]
}

def normalizeRelevantDeviceData(Map data) {
    def out = [:]
    (data ?: [:]).each { k, v ->
        def key = canonicalRelevantDeviceDataKey(k?.toString())
        if (key && v != null && v.toString().trim() != "") out[key] = v.toString().trim()
    }
    return out
}

def relevantDeviceDataChanged(Map before, Map after) {
    return normalizeRelevantDeviceData(before ?: [:]) != normalizeRelevantDeviceData(after ?: [:])
}

def findCurrentDriverFromEditHtml(String html) {
    if (!html) return null
    def selectMatcher = (html =~ /(?is)<select\b[^>]*(?:name|id)=["'][^"']*(?:deviceType|type)[^"']*["'][^>]*>.*?<\/select>/)
    while (selectMatcher.find()) {
        def selected = findSelectedOption(selectMatcher.group(0), true)
        if (selected?.text) return selected.text
    }
    return null
}

def findDriverTypeByName(String targetName, String preferredReadableType = null) {
    def target = targetName?.trim()
    if (!target) return null

    def targetNorm = normalizeDriverText(target)
    def catalog = getDriverCatalog()
    if (logDriverCatalogDebug || enableDebugLogging) {
        log.debug "Driver catalog contains ${catalog.size()} candidates. Looking for '${target}'."
    }

    def exact = catalog.findAll { normalizeDriverText(it.name) == targetNorm }
    def contains = catalog.findAll { normalizeDriverText(it.name)?.contains(targetNorm) }
    def candidates = exact ?: contains
    if (!candidates) return null

    candidates = candidates.collect { normalizeDriverSpec(it as Map) }.findAll { it.id }
    if (!candidates) return null

    if (preferredReadableType) {
        def pref = candidates.findAll { (it.readableType ?: "").equalsIgnoreCase(preferredReadableType) }
        if (pref) candidates = pref
    }

    // For the temporary generic driver, prefer the built-in/System Device driver
    // over any custom driver whose name happens to contain Device.
    if (targetNorm == "device") {
        def systemExact = candidates.findAll { (it.readableType ?: "").equalsIgnoreCase("System") && normalizeDriverText(it.name) == targetNorm }
        if (systemExact) candidates = systemExact
    }

    def chosen = candidates[0]
    if (logDriverCatalogDebug || enableDebugLogging) {
        log.debug "Matched driver '${target}' to id=${chosen.id}, readableType=${chosen.readableType}, name='${chosen.name}', source=${chosen.source}. Candidates=${candidates.collect { it.name + ':' + it.id + ':' + it.readableType }.take(10)}"
    }
    return chosen
}

def getDriverCatalog() {
    def catalog = []

    [
        [path: "/device/drivers", readableType: "System"],
        [path: "/hub2/userDeviceTypes", readableType: "User"]
    ].each { ep ->
        try {
            def raw = hubInternalGet(ep.path, null, 60)
            catalog.addAll(parseDriverCatalog(raw, ep.readableType, ep.path))
        } catch (Exception e) {
            if (enableDebugLogging || logDriverCatalogDebug) log.warn "Could not read driver catalog ${ep.path}: ${e.message}"
        }
    }

    // Dedupe by readableType/id/name.
    def seen = [] as Set
    def out = []
    catalog.each { c ->
        def n = normalizeDriverSpec(c as Map)
        if (n.id && n.name) {
            def key = "${n.readableType}|${n.id}|${normalizeDriverText(n.name)}"
            if (!seen.contains(key)) {
                seen << key
                out << n
            }
        }
    }
    return out
}

def parseDriverCatalog(String raw, String defaultReadableType, String source) {
    def catalog = []
    if (!raw) return catalog

    try {
        def parsed = new JsonSlurper().parseText(raw)
        collectDriverCandidatesFromJson(parsed, defaultReadableType, source, catalog)
    } catch (Exception ignored) {
        // Some endpoints/firmware builds may return HTML or another format.
    }

    // Also parse any <option value='id'>Name</option> fragments if present.
    def optionMatcher = (raw =~ /(?is)<option\b[^>]*>.*?<\/option>/)
    while (optionMatcher.find()) {
        def optionHtml = optionMatcher.group(0)
        def value = getAttr(optionHtml, "value")
        def text = htmlUnescape(stripTags(optionHtml)).trim()
        if (value && text) {
            catalog << [id: value, name: text, readableType: defaultReadableType, source: source]
        }
    }

    return catalog
}

def collectDriverCandidatesFromJson(obj, String defaultReadableType, String source, List out) {
    if (obj instanceof Map) {
        def id = firstNonBlankFromMap(obj, ["deviceTypeId", "driverTypeId", "typeId", "id", "value"])
        def name = firstNonBlankFromMap(obj, ["deviceTypeName", "typeName", "driverName", "displayName", "name", "label", "title", "text"])
        def readable = firstNonBlankFromMap(obj, ["deviceTypeReadableType", "typeReadableType", "readableType"])
        if (id != null && name != null) {
            out << [id: id.toString(), name: name.toString(), readableType: (readable ?: defaultReadableType).toString(), source: source]
        }
        obj.values().each { collectDriverCandidatesFromJson(it, defaultReadableType, source, out) }
    } else if (obj instanceof Collection) {
        obj.each { collectDriverCandidatesFromJson(it, defaultReadableType, source, out) }
    }
}

def firstNonBlankFromMap(Map m, List keys) {
    for (String k in keys) {
        if (m.containsKey(k)) {
            def v = m[k]
            if (v != null && !(v instanceof String && v.trim() == "")) return v
        }
    }
    return null
}

def driverCatalogSummaryForLog(String target) {
    try {
        def targetNorm = normalizeDriverText(target)
        def catalog = getDriverCatalog()
        def matches = catalog.findAll { normalizeDriverText(it.name)?.contains(targetNorm) }
        def sample = (matches ?: catalog).collect { "${it.name} [id=${it.id}, type=${it.readableType}, source=${it.source}]" }.take(12).join("; ")
        return sample ? "Catalog sample: ${sample}" : "Driver catalog was empty."
    } catch (Exception e) {
        return "Could not build driver catalog summary: ${e.message}"
    }
}

def pickValue(Map full, Map d, List paths, Object fallback = null) {
    for (String p in paths) {
        def v = getPathValue(d, p)
        if (isPresentValue(v)) return v
        v = getPathValue(full, p)
        if (isPresentValue(v)) return v
    }
    return fallback
}

def getPathValue(obj, String path) {
    if (!(obj instanceof Map) || !path) return null
    def cur = obj
    for (String part in path.tokenize('.')) {
        if (!(cur instanceof Map)) return null
        if (!cur.containsKey(part)) return null
        cur = cur[part]
    }
    return cur
}

def isPresentValue(v) {
    return v != null && !(v instanceof String && v.trim() == "")
}

def formValue(v) {
    if (v == null) return ""
    if (v instanceof Boolean) return v ? "true" : "false"
    if (v instanceof Collection) return v.collect { formValue(it) }.findAll { it != null }.join(',')
    if (v instanceof Map) {
        if (v.id != null) return v.id.toString()
        if (v.name != null) return v.name.toString()
        return jsonOutputCompat(v)
    }
    return v.toString()
}

def checkboxValue(v) {
    if (v == null) return "false"
    def s = v.toString().trim().toLowerCase()
    if (s in ["true", "on", "yes", "1"]) return "on"
    return "false"
}

def jsonOutputCompat(v) {
    // Avoid importing groovy.json.JsonOutput just to stringify rare nested values.
    return v?.toString() ?: ""
}

// The following helpers are still used for best-effort current-driver name
// detection on firmware that exposes a plain HTML Type dropdown. They are not
// used for posting driver changes in v1.03.

def findOptionInSelect(String selectHtml, String desiredText) {
    def optionMatcher = (selectHtml =~ /(?is)<option\b[^>]*>.*?<\/option>/)
    def desiredNorm = normalizeDriverText(desiredText)

    def best = null
    while (optionMatcher.find()) {
        def optionHtml = optionMatcher.group(0)
        def value = getAttr(optionHtml, "value")
        def text = htmlUnescape(stripTags(optionHtml)).trim()
        def textNorm = normalizeDriverText(text)

        if (textNorm == desiredNorm) {
            return [value: value ?: text, text: text]
        }

        if (!best && textNorm?.contains(desiredNorm)) {
            best = [value: value ?: text, text: text]
        }
    }

    return best
}

def surroundingFormHtml(String html, int selectStart, int selectEnd) {
    int formStart = html.lastIndexOf("<form", selectStart)
    int formEnd = html.indexOf("</form>", selectEnd)
    if (formStart >= 0 && formEnd > formStart) {
        return html.substring(formStart, formEnd + 7)
    }
    return null
}

def parseNamedInputs(String formHtml) {
    def fields = [:]

    def inputMatcher = (formHtml =~ /(?is)<input\b[^>]*>/)
    while (inputMatcher.find()) {
        def tag = inputMatcher.group(0)
        def name = getAttr(tag, "name")
        if (!name) continue

        def type = (getAttr(tag, "type") ?: "").toLowerCase()
        if ((type == "checkbox" || type == "radio") && !(tag ==~ /(?is).*?\bchecked\b.*?/)) {
            continue
        }

        fields[name] = getAttr(tag, "value") ?: ""
    }

    def textareaMatcher = (formHtml =~ /(?is)<textarea\b[^>]*>.*?<\/textarea>/)
    while (textareaMatcher.find()) {
        def tag = textareaMatcher.group(0)
        def name = getAttr(tag, "name")
        if (!name) continue
        fields[name] = htmlUnescape(stripTags(tag))
    }

    def selectMatcher = (formHtml =~ /(?is)<select\b[^>]*>.*?<\/select>/)
    while (selectMatcher.find()) {
        def selectHtml = selectMatcher.group(0)
        def name = getAttr(selectHtml, "name")
        if (!name) continue
        def selected = findSelectedOption(selectHtml)
        if (selected != null) fields[name] = selected
    }

    return fields
}

// -----------------------------------------------------------------------------
// Device commands
// -----------------------------------------------------------------------------

def buildCleanupCommandQueue(Map q) {
    // Optional deletions (all default OFF since v1.19), then Get Info. Get Info must stay last: it
    // repopulates fingerprint Device Data, and the strict-mode retry re-runs only the final command.
    def queue = []
    def options = q?.cleanupOptions ?: [:]
    if (options.scheduledJobs == true) queue << [cmd: "deleteAllScheduledJobs", args: [], argTypes: [], display: "deleteAllScheduledJobs"]
    if (options.childDevices == true) queue << [cmd: "deleteAllChildDevices", args: [], argTypes: [], display: "deleteAllChildDevices"]
    if (options.currentStates == true) queue << [cmd: "deleteAllCurrentStates", args: [], argTypes: [], display: "deleteAllCurrentStates"]
    if (options.stateVariables == true) queue << [cmd: "deleteAllStates", args: [], argTypes: [], display: "deleteAllStates"]
    queue << [
        cmd: "getInfo",
        args: [],
        argTypes: [],
        display: "getInfo",
        postDelaySeconds: safeInt(q?.getInfoPollSeconds, 2, 1, 15)
    ]
    return queue
}

def buildPostRestoreCommandQueue(Map q) {
    def queue = []
    def options = q?.postOptions ?: [:]

    // initialize() clears/rebuilds driver state, so it must precede configure(All).
    if (options.initialize != false) queue << [cmd: "initialize", args: [], argTypes: [], display: "initialize"]
    if (options.configureAll != false) queue << [cmd: "configure", args: ["All"], argTypes: ["ENUM"], display: "configure(All)"]
    if (options.configureNoArg == true) queue << [cmd: "configure", args: [], argTypes: [], display: "configure"]
    if (options.refreshAll != false) queue << [cmd: "refresh", args: ["All"], argTypes: ["ENUM"], display: "refresh(All)"]
    if (options.refresh != false) queue << [cmd: "refresh", args: [], argTypes: [], display: "refresh"]
    return queue
}

def submitDeviceCommandAsync(String deviceId, Map spec, String phase, int commandIndex) {
    if (!deviceId) throw new RuntimeException("No device ID supplied.")
    def cmd = spec?.cmd?.toString()?.trim()
    if (!cmd) throw new RuntimeException("No command name supplied.")

    def args = (spec?.args ?: []) as List
    def argTypes = (spec?.argTypes ?: []) as List

    def q = state.driverExchange ?: [:]
    if (!q.running) throw new RuntimeException("Queue is no longer running.")
    if (currentPendingDeviceCommand()) throw new RuntimeException("Another device command is already awaiting a callback.")

    def token = "${now()}-${deviceId}-${phase}-${commandIndex}"
    def pending = [
        token: token,
        deviceId: deviceId.toString(),
        phase: phase,
        index: commandIndex,
        display: spec?.display?.toString() ?: cmd,
        cmd: cmd,
        kind: spec?.kind?.toString(),
        postDelaySeconds: safeInt(spec?.postDelaySeconds, 0, 0, 60),
        submittedAt: nowFormatted(),
        submittedAtMs: now()
    ]

    // Confirmed transport: this mirrors Hubitat's Device Detail request and the
    // successful isolated device-8 test. There is no query string. The command is
    // carried in an application/json body containing id, method, and args.
    def jsonDeviceId
    try {
        jsonDeviceId = deviceId.toLong()
    } catch (Exception ignored) {
        jsonDeviceId = deviceId.toString()
    }
    // Hubitat's Device Detail page wraps typed arguments as objects, for example:
    //   {"type":"ENUM","value":"All"}
    // Untyped arguments remain plain values for compatibility with commands that do not expose
    // a Hubitat argument type. No-argument commands continue to send an empty args array.
    def jsonArgs = []
    args.eachWithIndex { value, int i ->
        def argType = i < argTypes.size() ? argTypes[i]?.toString()?.trim() : null
        if (argType) {
            jsonArgs << [type: argType, value: value]
        } else {
            jsonArgs << value
        }
    }

    Map jsonBody = [
        id: jsonDeviceId,
        method: cmd,
        args: jsonArgs
    ]

    def commandBase = q.commandBaseUrl?.toString()?.trim() ?: "http://127.0.0.1:8080"
    def commandPath = normalizePath(q.commandPath ?: deviceCommandPath ?: "/device/runmethod")
    def commandUri = "${commandBase}${commandPath}"
    def jsonBodyText = JsonOutput.toJson(jsonBody)

    def headers = [
        "Accept": "*/*",
        "Connection": "keep-alive",
        "X-Requested-With": "XMLHttpRequest",
        "Referer": "${commandBase}/device/edit/${urlEncodeComponent(deviceId)}",
        "Origin": commandBase
    ]
    def cookie = getHubSecurityCookie()
    if (cookie) headers["Cookie"] = cookie

    def params = [
        uri: commandUri,
        requestContentType: "application/json",
        contentType: "application/json",
        textParser: true,
        headers: headers,
        body: jsonBody
    ]

    pending.uri = commandUri
    pending.requestBody = jsonBodyText
    // atomicState is committed independently of the current app execution. This prevents the
    // local 127.0.0.1 callback from arriving before a regular state write becomes visible.
    storePendingDeviceCommand(pending)
    scheduleDriverExchangeWatchdog()

    if (enableDebugLogging) {
        log.debug "Submitting async JSON device command ${pending.display} to device ${deviceId} via ${commandUri}; body=${jsonBodyText}; token=${token}"
    }

    unschedule("deviceCommandTimeout")
    runIn(60, "deviceCommandTimeout")
    try {
        asynchttpPost("deviceCommandCallback", params, pending)
    } catch (Exception e) {
        unschedule("deviceCommandTimeout")
        clearPendingDeviceCommand(token)
        throw e
    }
}

def deviceCommandCallback(response, data) {
    def pending = data instanceof Map ? data : [:]
    def q = state.driverExchange ?: [:]

    if (!q.running) {
        if (enableDebugLogging) log.debug "Ignoring async device-command callback because the queue is no longer running."
        return
    }
    def registered = currentPendingDeviceCommand()
    boolean exactMatch = pending?.token && registered?.token?.toString() == pending.token.toString()
    boolean earlyMatch = pending?.token && !registered &&
        q.currentDeviceId?.toString() == pending.deviceId?.toString() &&
        q.activeCommandPhase?.toString() == pending.phase?.toString() &&
        safeInt(q.activeCommandIndex, 0, 0, 999) == safeInt(pending.index, -1, -1, 999)
    if (!exactMatch && !earlyMatch) {
        log.warn "Ignoring stale or unmatched device-command callback. Returned token=${pending?.token}; atomic pending token=${registered?.token}; phase/index=${q.activeCommandPhase}/${q.activeCommandIndex}."
        return
    }
    if (earlyMatch) {
        log.warn "Recovered a fast device-command callback that arrived before the atomic pending token was visible: ${pending.display} on device ${pending.deviceId}."
    }

    clearPendingDeviceCommand(pending.token?.toString())
    unschedule("deviceCommandTimeout")

    Integer status = null
    boolean hasError = false
    String responseText = ""
    String errorText = ""
    try { status = response?.getStatus()?.toString()?.toInteger() } catch (Exception ignored) {
        try { status = response?.status?.toString()?.toInteger() } catch (Exception ignored2) { }
    }
    try { hasError = response?.hasError() == true } catch (Exception ignored) { }
    try { responseText = response?.getData()?.toString() ?: "" } catch (Exception ignored) { }
    if (hasError || status == null || status < 200 || status >= 300) {
        try { errorText = response?.getErrorMessage()?.toString() ?: "" } catch (Exception ignored) { }
        if (!errorText) {
            try { errorText = response?.getErrorData()?.toString() ?: "" } catch (Exception ignored) { }
        }
        if (!errorText) errorText = responseText
        if (!errorText) errorText = "HTTP ${status != null ? status : 'unknown'}"
    }

    def responseLower = responseText.toLowerCase()
    def commandErrorMarkers = ["missingmethodexception", "no signature of method", "command not found", "unknown command", "not a supported command", "server error"]
    def marker = commandErrorMarkers.find { responseLower.contains(it) }

    Boolean hubSuccess = null
    String hubMessage = null
    if (responseText?.trim()?.startsWith("{")) {
        try {
            def parsed = new JsonSlurper().parseText(responseText)
            if (parsed instanceof Map && parsed.containsKey("success")) hubSuccess = parsed.success == true
            if (parsed instanceof Map && parsed.message != null) hubMessage = parsed.message.toString()
        } catch (Exception ignored) { }
    }

    boolean success = !hasError && status != null && status >= 200 && status < 300 && !marker && hubSuccess != false
    if (marker) errorText = "Hub response indicates command failure (${marker}): ${responseText.take(240)}"
    if (hubSuccess == false) errorText = hubMessage ?: "Hub returned success=false: ${responseText.take(240)}"

    if (enableDebugLogging) {
        log.debug "Async device-command callback token=${pending.token}; status=${status}; hasError=${hasError}; success=${success}; response=${responseText.take(160)}"
    }
    recordAsyncCommandResult(success, pending, errorText, status)
}

def deviceCommandTimeout() {
    def q = state.driverExchange ?: [:]
    def pending = currentPendingDeviceCommand()
    if (!q.running || !pending) return
    log.warn "Async device command timed out waiting for callback: ${pending.display} on device ${pending.deviceId}; token=${pending.token}"
    recordAsyncCommandResult(false, pending, "No asynchronous JSON /device/runmethod callback was received within 60 seconds.", null)
}

def recordAsyncCommandResult(boolean success, Map pending, String errorText = null, Integer status = null) {
    def q = state.driverExchange ?: [:]
    if (!q.running) return

    def id = pending?.deviceId?.toString() ?: q.currentDeviceId?.toString()
    if (!id) {
        failCurrentDevice(q, null, "Internal error: async command result has no device ID.")
        return
    }

    def processedTokens = (q.processedCommandTokens ?: []) as List
    if (pending?.token && processedTokens.contains(pending.token.toString())) {
        if (enableDebugLogging) log.debug "Ignoring duplicate result for already processed async token=${pending.token}."
        return
    }
    int expectedIndex = safeInt(q.activeCommandIndex, 0, 0, 999)
    int returnedIndex = safeInt(pending?.index, expectedIndex, 0, 999)
    if (q.currentDeviceId?.toString() != id ||
        q.activeCommandPhase?.toString() != pending?.phase?.toString() ||
        returnedIndex != expectedIndex) {
        log.warn "Ignoring obsolete async result token=${pending?.token}; returned device/phase/index=${id}/${pending?.phase}/${returnedIndex}, current=${q.currentDeviceId}/${q.activeCommandPhase}/${expectedIndex}."
        return
    }

    clearPendingDeviceCommand(pending?.token?.toString())
    q.pendingCommand = null
    int idx = returnedIndex
    def result = getResult(q, id)
    def display = pending?.display?.toString() ?: pending?.cmd?.toString() ?: "command"
    def phase = pending?.phase?.toString() ?: q.activeCommandPhase?.toString()

    if (phase == "firmware") {
        q.activeCommandIndex = idx + 1
        if (pending?.token) {
            processedTokens << pending.token.toString()
            q.processedCommandTokens = processedTokens.takeRight(20)
        }
        if (success) log.info "Executed ${display} on device ${id} via ASYNC JSON LOOPBACK${status != null ? ' (HTTP ' + status + ')' : ''}"
        q = markExchangeProgress(q, "Completed ${display} on device ${id}")
        handleFirmwareCommandResult(q, result, pending, success, errorText ?: "Unknown asynchronous command failure.")
        return
    }

    if (success) {
        if (phase == "cleanup") {
            result.cleanupCommands = result.cleanupCommands ?: []
            result.cleanupCommands << display
        } else {
            result.postRestoreCommands = result.postRestoreCommands ?: []
            result.postRestoreCommands << display
        }
        log.info "Executed ${display} on device ${id} via ASYNC JSON LOOPBACK${status != null ? ' (HTTP ' + status + ')' : ''}"
    } else {
        def msg = errorText ?: "Unknown asynchronous command failure."
        if (phase == "cleanup") {
            result.cleanupErrors = result.cleanupErrors ?: []
            result.cleanupErrors << [command: display, error: msg]
            result.warnings = (result.warnings ?: []) + ["Cleanup/Get Info warning: ${display}: ${msg}"]
            log.warn "Cleanup/Get Info command failed for ${result.name} [${id}]: ${display}: ${msg}"
        } else {
            result.postRestoreErrors = result.postRestoreErrors ?: []
            result.postRestoreErrors << [command: display, error: msg]
            result.warnings = (result.warnings ?: []) + ["Post-restore warning: ${display}: ${msg}"]
            log.warn "Post-restore command failed for ${result.name} [${id}]: ${display}: ${msg}"
        }
    }

    q.activeCommandIndex = idx + 1
    if (pending?.token) {
        processedTokens << pending.token.toString()
        q.processedCommandTokens = processedTokens.takeRight(20)
    }
    q = markExchangeProgress(q, "Completed ${display} on device ${id}")
    q.results[id] = result
    state.driverExchange = q

    if (phase == "cleanup") {
        int delaySeconds = safeInt(q.cleanupCommandSpacingSeconds, 1, 1, 30)
        if (success && pending?.cmd?.toString() == "getInfo") {
            fetchDeviceDetailHtml(id, "Get Info command", true)
            q.fingerprintGetInfoAttempts = safeInt(q.fingerprintGetInfoAttempts, 0, 0, 5) + 1
            q.fingerprintVerifyStartedAt = now()
            delaySeconds = safeInt(pending?.postDelaySeconds, safeInt(q.getInfoPollSeconds, 2, 1, 15), 1, 15)
            q.message = "Get Info attempt ${q.fingerprintGetInfoAttempts}/${safeInt(q.getInfoMaxAttempts, 2, 1, 5)} was accepted. Polling fresh Device Data while the temporary Device driver remains active."
            result.message = q.message
            q.results[id] = result
            state.driverExchange = q
            log.info q.message
        } else if (success && safeInt(pending?.postDelaySeconds, 0, 0, 60) > 0) {
            delaySeconds = safeInt(pending.postDelaySeconds, 5, 1, 60)
        } else {
            result.message = "${success ? 'Executed' : 'Finished with warning'} ${display}; waiting ${delaySeconds}s before the next Get Info step."
            q.results[id] = result
            state.driverExchange = q
        }
        scheduleExchangeStep(q, delaySeconds, "driverExchangeCleanupCommandStep", "continue cleanup queue after ${display}")
    } else {
        int delaySeconds = safeInt(q.postCommandSpacingSeconds, 5, 1, 60)
        result.message = "${success ? 'Executed' : 'Finished with warning'} ${display}; waiting ${delaySeconds}s before the next post-restore step."
        q.results[id] = result
        state.driverExchange = q
        scheduleExchangeStep(q, delaySeconds, "driverExchangePostCommandStep", "continue post-restore queue after ${display}")
    }
}

def assertSuccessfulInternalResponse(resp, String actionLabel, boolean allowRedirect = true) {
    if (resp == null) throw new RuntimeException("${actionLabel} returned no HTTP response.")
    Integer status = null
    try { status = resp.status?.toString()?.toInteger() } catch (Exception ignored) { }
    if (status == null) throw new RuntimeException("${actionLabel} returned no HTTP status.")
    int upperExclusive = allowRedirect ? 400 : 300
    if (status < 200 || status >= upperExclusive) {
        throw new RuntimeException("${actionLabel} returned HTTP ${status}: ${resp.data?.toString()?.take(240)}")
    }
}

// -----------------------------------------------------------------------------
// -----------------------------------------------------------------------------
// JSON device-command transport is implemented above with asynchttpPost() callbacks.
// -----------------------------------------------------------------------------

// Internal HTTP helpers
// -----------------------------------------------------------------------------

def getHubSecurityCookie() {
    if (hubSecurityEnabled != true) return null

    if (!hubSecurityUser || !hubSecurityPassword) {
        throw new RuntimeException("Hub Security is enabled but username/password are not configured.")
    }

    if (state.hubSecurityCookie && state.hubSecurityCookieExpiry && state.hubSecurityCookieExpiry > now()) {
        return state.hubSecurityCookie
    }

    def cookie = null
    httpPost([
        uri: "http://127.0.0.1:8080",
        path: "/login",
        body: [username: hubSecurityUser, password: hubSecurityPassword],
        textParser: true,
        ignoreSSLIssues: true,
        timeout: 30
    ]) { resp ->
        cookie = resp?.headers?.'Set-Cookie'?.toString()?.split(";")?.getAt(0)
    }

    if (!cookie) throw new RuntimeException("Hub Security login returned no cookie.")

    state.hubSecurityCookie = cookie
    state.hubSecurityCookieExpiry = now() + (30 * 60 * 1000)
    return cookie
}

private boolean shouldRetryWithFreshCookie(Exception e, boolean isRetry) {
    if (!isRetry && hubSecurityEnabled == true && (e.message?.contains("401") || e.message?.contains("403") || e.message?.contains("Unauthorized"))) {
        state.remove("hubSecurityCookie")
        state.remove("hubSecurityCookieExpiry")
        return true
    }
    return false
}

def hubInternalGet(String path, Map query = null, int timeout = 30, boolean isRetry = false) {
    def cookie = getHubSecurityCookie()
    def params = [
        uri: "http://127.0.0.1:8080",
        path: normalizePath(path),
        textParser: true,
        ignoreSSLIssues: true,
        timeout: timeout
    ]
    if (query) params.query = query
    params.headers = ["Cache-Control": "no-cache, no-store, must-revalidate", "Pragma": "no-cache"]
    if (cookie) params.headers["Cookie"] = cookie

    def responseText = null
    try {
        httpGet(params) { resp ->
            try {
                responseText = resp.data.text
            } catch (Exception readErr) {
                responseText = resp.data?.toString()
            }
        }
    } catch (Exception e) {
        if (shouldRetryWithFreshCookie(e, isRetry)) return hubInternalGet(path, query, timeout, true)
        throw e
    }

    return responseText
}

def hubInternalPostForm(String path, Map body, int timeout = 60, boolean isRetry = false) {
    def cookie = getHubSecurityCookie()
    def params = [
        uri: "http://127.0.0.1:8080",
        path: normalizePath(path),
        requestContentType: "application/x-www-form-urlencoded",
        textParser: true,
        headers: ["Connection": "keep-alive"],
        body: body,
        timeout: timeout,
        ignoreSSLIssues: true
    ]
    if (cookie) params.headers["Cookie"] = cookie

    def result = null
    try {
        httpPost(params) { resp ->
            def responseData = resp.data
            try {
                responseData = responseData.text
            } catch (Exception readErr) {
                responseData = responseData?.toString()
            }
            result = [
                status: resp.status,
                location: resp.headers?.'Location'?.toString(),
                data: responseData
            ]
        }
    } catch (Exception e) {
        if (shouldRetryWithFreshCookie(e, isRetry)) return hubInternalPostForm(path, body, timeout, true)
        throw e
    }

    return result
}

// -----------------------------------------------------------------------------
// Best-effort Device Data summary
// -----------------------------------------------------------------------------

def summarizeRelevantDeviceData(String deviceId, boolean bypassCache = false) {
    try {
        def full = getDeviceFullJsonMap(deviceId, bypassCache)
        def out = [:]
        collectRelevantDeviceData(full, out)
        return out
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Could not summarize Device Data for ${deviceId}: ${e.message}"
        return [:]
    }
}

def collectRelevantDeviceData(obj, Map out) {
    if (obj instanceof Map) {
        def nameValue = obj.name ?: obj.key ?: obj.dataName
        if (nameValue && obj.containsKey("value") && isScalarValue(obj.value) && isRelevantDeviceDataKey(nameValue.toString())) {
            out[nameValue.toString()] = obj.value?.toString()
        }
        obj.each { k, v ->
            if (isScalarValue(v) && isRelevantDeviceDataKey(k?.toString())) {
                out[k.toString()] = v?.toString()
            } else if (v instanceof Map || v instanceof Collection) {
                collectRelevantDeviceData(v, out)
            }
        }
    } else if (obj instanceof Collection) {
        obj.each { collectRelevantDeviceData(it, out) }
    }
}

// -----------------------------------------------------------------------------
// Firmware signature helpers
// -----------------------------------------------------------------------------
//
// Sources, by trust:
//   fwVersion / fwDate     Inovelli driver state, written when the switch answers a Basic-cluster read
//                          (SW Build ID 0x4000 / date code 0x0006). Reflects the running image, but only
//                          refreshes when refresh() runs. Device-confirmed.
//   softwareBuild          Hubitat Device Data. Updated by the platform around Get Info / OTA. Used as a
//                          fallback indicator only when fwVersion is not visible.
//   firmwareMT             Hubitat Device Data from the switch's OTA Query Next Image request. Shown for
//                          information only: the switch sends that request at the START of an OTA session
//                          with its old version, so it must not be read as a completion signal.

def canonicalFirmwareKey(String key) {
    def n = key?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") ?: ""
    def aliases = [
        fwversion: "fwVersion",
        firmwareversion: "firmwareVersion",
        fwdate: "fwDate",
        softwarebuild: "softwareBuild",
        softwarebuildid: "softwareBuild",
        firmwaremt: "firmwareMT"
    ]
    return aliases[n]
}

def readFirmwareSignature(String deviceId) {
    def out = [:]
    try {
        def full = getDeviceFullJsonMap(deviceId, true)
        collectFirmwareFields(full, out)
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Could not read firmware fields for ${deviceId}: ${e.message}"
    }
    return out
}

def collectFirmwareFields(obj, Map out) {
    if (obj instanceof Map) {
        // name/value pair entries, e.g. [name: "fwVersion", value: "3.04"]
        def nameValue = obj.name ?: obj.key ?: obj.dataName
        if (nameValue && obj.containsKey("value") && isScalarValue(obj.value)) {
            def key = canonicalFirmwareKey(nameValue.toString())
            def v = obj.value?.toString()?.trim()
            if (key && v && !out.containsKey(key)) out[key] = v
        }
        obj.each { k, v ->
            if (isScalarValue(v)) {
                def key = canonicalFirmwareKey(k?.toString())
                def s = v?.toString()?.trim()
                if (key && s && !out.containsKey(key)) out[key] = s
            } else if (v instanceof Map || v instanceof Collection) {
                collectFirmwareFields(v, out)
            }
        }
    } else if (obj instanceof Collection) {
        obj.each { collectFirmwareFields(it, out) }
    }
}

def firmwareField(Map sig, String key) {
    def v = sig?.get(key)
    def s = v?.toString()?.trim()
    return s ? s : null
}

def normalizeFirmwareValue(String v) {
    def s = v?.toString()?.trim()?.toLowerCase() ?: ""
    if (s.startsWith("0x")) s = s.substring(2)
    return s
}

def firmwareFieldChanged(Map before, Map after, String key) {
    def b = firmwareField(before, key)
    def a = firmwareField(after, key)
    return b != null && a != null && normalizeFirmwareValue(b) != normalizeFirmwareValue(a)
}

// Device-confirmed version keys visible in this signature.
def firmwareConfirmedKeys(Map sig) {
    return ["fwVersion", "firmwareVersion"].findAll { firmwareField(sig, it) != null }
}

// For the "already at target" skip: trust the device-confirmed version when visible, otherwise softwareBuild.
def firmwareSkipKeys(Map sig) {
    return firmwareConfirmedKeys(sig) ?: ["softwareBuild"]
}

def parseFirmwareTargets(value) {
    if (!value) return []
    return value.toString().split(",").collect { it.trim() }.findAll { it }
}

def firmwareMatchesTargets(Map sig, List keys, List targets) {
    if (!sig || !keys || !targets) return false
    def wanted = targets.collect { normalizeFirmwareValue(it?.toString()) }.findAll { it }
    return keys.any { k ->
        def v = firmwareField(sig, k)
        v != null && wanted.contains(normalizeFirmwareValue(v))
    }
}

def firmwareSummary(Map sig) {
    if (!sig) return "[no firmware fields visible]"
    def parts = ["fwVersion", "firmwareVersion", "fwDate", "softwareBuild", "firmwareMT"].findAll { firmwareField(sig, it) != null }.collect { "${it}=${firmwareField(sig, it)}" }
    return parts ? parts.join(", ") : "[no firmware fields visible]"
}

def isRelevantDeviceDataKey(String key) {
    def n = key?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") ?: ""
    return n in ["application", "endpointid", "profileid", "firmwaremt", "manufacturer", "model", "softwarebuild", "softwarebuildid", "inclusters", "outclusters"]
}

def relevantDeviceDataValue(Map data, String wantedKey) {
    if (!data || !wantedKey) return null
    def wanted = wantedKey.toLowerCase().replaceAll(/[^a-z0-9]/, "")
    def entry = data.find { k, v ->
        k?.toString()?.toLowerCase()?.replaceAll(/[^a-z0-9]/, "") == wanted
    }
    def value = entry?.value
    return value != null && value.toString().trim() != "" ? value : null
}

def isScalarValue(v) {
    return v == null || v instanceof CharSequence || v instanceof Number || v instanceof Boolean
}

// -----------------------------------------------------------------------------
// UI / rendering
// -----------------------------------------------------------------------------

// -----------------------------------------------------------------------------
// Live status (Hubitat server-side live update, firmware 2.3.7.114+)
// -----------------------------------------------------------------------------

def liveStatusEventName() {
    return "zdeuStatus${app.id}"
}

// Wraps the status block in an element Hubitat re-renders when the app's location event fires.
def liveStatusHtml(boolean compact) {
    def mode = (liveStatusMode ?: "device").toString()
    def inner = renderStatusHtml(compact)
    if (mode == "off") return inner
    def elementId = compact ? "zdeu-status-compact" : "zdeu-status-full"
    return "<div id='${elementId}' class='ssr-location-state-${liveStatusEventName()}'>${inner}</div>"
}

// Called by Hubitat for each element tagged ssr-location-state-<event> when that event fires.
String processServerSideRender(Map event) {
    boolean compact = event?.elementId?.toString()?.contains("compact") ?: false
    try {
        return renderStatusHtml(compact)
    } catch (Exception e) {
        log.warn "Live status render failed: ${e.message}"
        return "<p>Status temporarily unavailable; use Refresh Status Page.</p>"
    }
}

def publishLiveStatus(String reason, boolean stepLevel = false) {
    def mode = (liveStatusMode ?: "device").toString()
    if (mode == "off") return
    if (stepLevel && mode != "step") return
    try {
        sendLocationEvent(
            name: liveStatusEventName(),
            value: (reason ?: "update").take(200),
            descriptionText: "${app.label ?: app.name}: ${reason ?: 'status update'}",
            isStateChange: true
        )
    } catch (Exception e) {
        if (enableDebugLogging) log.debug "Live status event failed: ${e.message}"
    }
}

def renderReadinessHtml() {
    def devices = selectedDeviceList()
    def html = new StringBuilder()
    html << "<div style='border:1px solid #ddd;border-radius:6px;padding:10px;background:#fafafa;'>"
    html << "<div><b>Selected devices that will be frozen into the next queue:</b> ${devices?.size() ?: 0}</div>"
    if (devices) {
        html << "<ol style='margin:6px 0 8px 22px;padding:0;'>"
        devices.each { d ->
            def name = d?.displayName ?: d?.label ?: d?.name ?: d?.id
            html << "<li>${htmlEscape(name)} <span style='color:#666;'>[ID ${htmlEscape(d?.id)}]</span></li>"
        }
        html << "</ol>"
    }
    html << "<div><b>Mode:</b> ${dryRun ? 'Dry run' : 'LIVE MUTATION'}</div>"
    if (runFirmwareUpdateOpt != false) {
        def targets = parseFirmwareTargets(firmwareTargetVersions)
        def probeText = firmwareProbeOpt != false ? "refresh() probe every ${safeInt(firmwareProbeIntervalMinutes, 5)} min" : "no probing (usually waits the full maximum)"
        html << "<div><b>Firmware:</b> updateFirmware on the current driver, then wait up to ${safeInt(firmwareMaxWaitMinutes, 30)} min; ${htmlEscape(probeText)}; poll every ${safeInt(firmwarePollSeconds, 30)}s; ${safeInt(firmwarePostUpdateSettleSeconds, 90)}s settle after a new version is seen; targets: ${htmlEscape(targets ? targets.join(', ') + (skipWholeCycleAtTarget != false ? ' (devices already there skip the whole cycle)' : ' (devices already there skip only updateFirmware)') : 'none (no skipping)')}</div>"
        html << "<div><b>Worst-case run time:</b> about ${Math.round((((devices?.size() ?: 0) * (safeInt(firmwareMaxWaitMinutes, 30) + 3)) / 6.0) as double) / 10.0} h for ${devices?.size() ?: 0} device(s) if no update is ever detected early.</div>"
    } else {
        html << "<div><b>Firmware:</b> skipped</div>"
    }
    html << "<div><b>Temporary driver:</b> ${htmlEscape(genericDeviceDriverName ?: 'Device')}</div>"
    html << "<div><b>Restore:</b> ${htmlEscape((restoreMode ?: 'original') == 'original' ? 'Original detected driver per device' : (targetDriverName ?: ''))}</div>"
    def verifyModeText = [accepted: 'command accepted; warn if no visible data change', changed: 'require a Device Data change, or softwareBuild = switch-reported fwVersion', inClusters: 'require In Clusters'][(getInfoVerificationMode ?: 'accepted').toString()] ?: (getInfoVerificationMode ?: 'accepted')
    html << "<div><b>Temporary-driver step:</b> ${htmlEscape(readinessCleanupText())}Get Info; Device Detail HTML is fetched after Type changes and Get Info; verification=${htmlEscape(verifyModeText)}; poll every ${safeInt(getInfoPollSeconds, 2)}s for up to ${safeInt(getInfoSettleSeconds, 15)}s per attempt</div>"
    def post = []
    if (runInitializeOpt != false) post << 'initialize()'
    if (runConfigureOpt != false) post << 'configure(All)'
    if (runConfigureNoArgOpt == true) post << 'configure()'
    if (runRefreshAllOpt != false) post << 'refresh(All)'
    if (runRefreshOpt != false) post << 'refresh()'
    html << "<div><b>Post-restore:</b> ${htmlEscape(post ? post.join(' → ') : 'none')}</div>"
    html << "<div><b>Device-command transport:</b> Hubitat asynchronous JSON loopback (<code>POST http://127.0.0.1:8080/device/runmethod</code>; JSON body contains <code>id</code>, <code>method</code>, and <code>args</code>)</div>"
    html << "<div><b>Delay:</b> ${safeInt(saveSettleSeconds, 5)}s after each Type post; Get Info polling as shown above; ${safeInt(postCommandSpacingSeconds, 5)}s between post-restore commands; ${safeInt(deviceDataSettleSeconds, 20)}s final data settle; ${safeInt(betweenDeviceSeconds, 20)}s between devices</div>"
    html << "<div><b>Queue watchdog:</b> checks every 30s and attempts recovery after ${safeInt(watchdogStallSeconds, 90)}s without the expected continuation.</div>"
    html << "<div style='color:#8a4b00;margin-top:6px;'><b>Safety:</b> Get Info and post-restore commands are blocked unless the hub reports the expected deviceTypeId after each Type change.</div>"
    if (dryRun == false && confirmPhrase?.trim() != "EXCHANGE") {
        html << "<div style='color:#b00020;font-weight:bold;margin-top:6px;'>Type EXCHANGE in the confirmation box before starting a live run.</div>"
    }
    html << "</div>"
    return html.toString()
}

def renderStatusHtml(boolean compact = false) {
    def q = state.driverExchange
    if (!q) return "<p>No driver exchange queue has been run yet.</p>"

    def results = q.results ?: [:]
    def order = q.order ?: []
    int total = safeInt(q.total, order.size())
    int idx = safeInt(q.index, 0)
    int completed = results.values().count { (it.status ?: "") == "Completed" || (it.status ?: "") == "Dry run" }
    int failed = results.values().count { (it.status ?: "") == "Failed" }
    int warned = results.values().count { (it.warnings ?: []).size() > 0 }

    def statusText = q.running ? "Running" : (q.cancelled ? "Cancelled" : (q.completed ? "Completed" : "Stopped"))
    def color = q.running ? "#0b79d0" : (q.cancelled ? "#d08400" : (failed ? "#b00020" : "#2e7d32"))

    def html = new StringBuilder()
    html << """
        <div style='border:1px solid #ddd;border-radius:6px;padding:10px;background:#fafafa;'>
            <div><b>Status:</b> <span style='color:${color};font-weight:bold;'>${htmlEscape(statusText)}</span></div>
            <div><b>Mode:</b> ${q.dryRun ? 'Dry run' : 'Live mutation'}</div>
            <div><b>Started:</b> ${htmlEscape(q.startedAt ?: '')}</div>
            <div><b>Completed:</b> ${htmlEscape(q.completedAt ?: '')}</div>
            <div><b>Elapsed:</b> ${q.startedAtMs ? formatDuration((q.running ? now() : safeLong(q.completedAtMs, now())) - safeLong(q.startedAtMs, now())) : ''}</div>
            <div><b>Progress:</b> ${Math.min(idx, total)} / ${total}</div>
            <div><b>Completed/Dry:</b> ${completed}; <b>Failed:</b> ${failed}; <b>Warnings:</b> ${warned}</div>
            <div><b>Current message:</b> ${htmlEscape(q.message ?: '')}</div>
            <div><b>Last progress:</b> ${htmlEscape(q.lastProgressAtText ?: '')} — ${htmlEscape(q.lastProgress ?: '')}</div>
            <div><b>Expected continuation:</b> ${htmlEscape(q.expectedDescription ?: q.expectedHandler ?: 'none')}; <b>Recoveries:</b> ${safeInt(q.watchdogRecoveries, 0)}</div>
        </div>
    """

    if (!compact) {
        html << """
            <style>
                .exchange-table { border-collapse: collapse; width: 100%; margin-top: 10px; font-size: 12px; }
                .exchange-table th, .exchange-table td { border: 1px solid #ddd; padding: 6px; text-align: left; vertical-align: top; }
                .exchange-table th { background: #607D8B; color: white; }
                .exchange-table tr:nth-child(even) { background: #f5f5f5; }
                .nowrap { white-space: nowrap; }
            </style>
            <table class='exchange-table'>
                <thead>
                    <tr>
                        <th>#</th>
                        <th>Device</th>
                        <th>Status</th>
                        <th>Original</th>
                        <th>Target</th>
                        <th>Firmware</th>
                        <th>Cleanup / Get Info</th>
                        <th>Post-Restore</th>
                        <th>Message / Warnings</th>
                    </tr>
                </thead>
                <tbody>
        """

        order.eachWithIndex { did, i ->
            did = did.toString()
            def r = results[did] ?: [name: q.names?.get(did) ?: did, status: "Not started", originalDriver: q.originalTypes?.get(did)]
            def warningText = (r.warnings ?: []).collect { htmlEscape(it) }.join("<br>")
            def recoveryText = (r.recoveries ?: []).collect { htmlEscape(it) }.join("<br>")
            def msg = r.error ?: r.message ?: ""
            String cycleText = ""
            if (r.startedAtMs) {
                if (r.completedAtMs) {
                    cycleText = "Cycle: " + formatDuration(safeLong(r.completedAtMs, 0L) - safeLong(r.startedAtMs, 0L))
                } else if (q.running && q.currentDeviceId?.toString() == did) {
                    cycleText = "Running: " + formatDuration(now() - safeLong(r.startedAtMs, now()))
                }
            }
            def fwCell = r.firmwareStatus ? htmlEscape(r.firmwareStatus) : ""
            if (r.firmwareUpdateRequestedAtMs) {
                long fwEnd = r.firmwareUpdateEndedAtMs ? safeLong(r.firmwareUpdateEndedAtMs, 0L) : (q.running && q.currentDeviceId?.toString() == did ? now() : 0L)
                if (fwEnd > 0L) fwCell += "<br><span style='color:#666;'>${r.firmwareUpdateEndedAtMs ? 'update took' : 'waiting'}: ${htmlEscape(formatDuration(fwEnd - safeLong(r.firmwareUpdateRequestedAtMs, fwEnd)))}</span>"
            }
            if (r.firmwareBefore) fwCell += "<br><span style='color:#666;'>before: ${htmlEscape(firmwareSummary(r.firmwareBefore as Map))}</span>"
            def fwLatest = r.firmwareAfter ?: r.firmwareLatest
            if (fwLatest && fwLatest != r.firmwareBefore) fwCell += "<br><span style='color:#666;'>${r.firmwareAfter ? 'after' : 'latest'}: ${htmlEscape(firmwareSummary(fwLatest as Map))}</span>"
            html << """
                <tr>
                    <td class='nowrap'>${i + 1}</td>
                    <td><a href='/device/edit/${htmlEscape(did)}' target='_blank'>${htmlEscape(r.name ?: did)}</a></td>
                    <td class='nowrap'>${htmlEscape(r.status ?: '')}<br><span style='color:#666;'>${htmlEscape(r.phase ?: '')}</span>${cycleText ? '<br><span style="color:#666;">' + htmlEscape(cycleText) + '</span>' : ''}</td>
                    <td>${htmlEscape(r.originalDriver ?: '')}</td>
                    <td>${htmlEscape(r.targetDriver ?: '')}</td>
                    <td>${fwCell}</td>
                    <td>${htmlEscape((r.cleanupCommands ?: []).join(', '))}</td>
                    <td>${htmlEscape((r.postRestoreCommands ?: []).join(', '))}</td>
                    <td>${htmlEscape(msg)}${warningText ? '<br><span style="color:#b00020;">' + warningText + '</span>' : ''}${recoveryText ? '<br><span style="color:#8a4b00;">' + recoveryText + '</span>' : ''}</td>
                </tr>
            """
        }

        html << """
                </tbody>
            </table>
        """
    }

    return html.toString()
}

// -----------------------------------------------------------------------------
// General helpers
// -----------------------------------------------------------------------------

def selectedDeviceList() {
    if (!selectedDevices) return []
    def raw = selectedDevices instanceof Collection ? (selectedDevices as List) : [selectedDevices]
    def byId = new LinkedHashMap()
    raw.each { d ->
        def id = d?.id?.toString()
        if (id && !byId.containsKey(id)) byId[id] = d
    }
    return byId.values() as List
}

def findSelectedDeviceById(id) {
    id = id?.toString()
    return selectedDeviceList().find { d -> d?.id?.toString() == id }
}

def getResult(q, id) {
    q = q ?: [:]
    id = id?.toString()
    def results = q.results ?: [:]
    def r = results[id]
    if (!r) r = [id: id, name: q.names?.get(id) ?: id]
    return r
}

def safeLong(value, Long defaultValue = 0L, Long minValue = null, Long maxValue = null) {
    Long result = defaultValue
    try {
        if (value != null && value.toString().trim() != "") result = value.toString().toBigDecimal().toLong()
    } catch (Exception ignored) {
        result = defaultValue
    }
    if (minValue != null && result < minValue) result = minValue
    if (maxValue != null && result > maxValue) result = maxValue
    return result
}

def safeInt(value, Integer defaultValue = 0, Integer minValue = null, Integer maxValue = null) {
    Integer result = defaultValue
    try {
        if (value != null && value.toString().trim() != "") {
            result = value.toString().toBigDecimal().toInteger()
        }
    } catch (Exception ignored) {
        result = defaultValue
    }

    if (minValue != null && result < minValue) result = minValue
    if (maxValue != null && result > maxValue) result = maxValue
    return result
}

def urlEncodeComponent(value) {
    def s = value == null ? "" : value.toString()
    return s
        .replace("%", "%25")
        .replace(" ", "%20")
        .replace("&", "%26")
        .replace("?", "%3F")
        .replace("#", "%23")
        .replace("=", "%3D")
        .replace("+", "%2B")
        .replace("/", "%2F")
        .replace(":", "%3A")
        .replace("[", "%5B")
        .replace("]", "%5D")
}

def formatDuration(ms) {
    long total = ((Long) Math.max(0L, safeLong(ms, 0L) as long)).intdiv(1000L)
    long h = total.intdiv(3600L)
    long m = (total % 3600L).intdiv(60L)
    long sec = total % 60L
    if (h > 0L) return "${h}h ${m}m"
    if (m > 0L) return "${m}m ${sec}s"
    return "${sec}s"
}

// -----------------------------------------------------------------------------
// Operating profiles
// -----------------------------------------------------------------------------

def profileOptions() {
    return [
        "inovelli": "Inovelli Blue Series: firmware update + driver exchange",
        "otherZigbee": "Other Zigbee: firmware update + driver exchange",
        "exchangeOnly": "Driver exchange only (no firmware, generic commands)",
        "custom": "Custom (no preset; keep my settings)"
    ]
}

def profileDescription(String profile) {
    switch (profile) {
        case "inovelli":
            return "Firmware update with refresh() version probing and early completion detection; Get Info 'changed' verification; post-restore initialize() → configure(All) → refresh(All). Cleanup off. Enter your target firmware version below to skip current switches."
        case "otherZigbee":
            return "Firmware update without probing (most non-Inovelli drivers do not store the running version, so expect the full maximum wait); Get Info 'accepted' verification; post-restore configure() → refresh(). Cleanup off. Target skipping compares against Hubitat's softwareBuild Device Data."
        case "exchangeOnly":
            return "No firmware step. Device → Get Info → restore, then configure() → refresh(). Get Info 'accepted' verification. Cleanup off (turn individual deletions on if needed)."
        case "custom":
            return "No preset is applied; every option keeps its current value."
        default:
            return null
    }
}

def profilePresets() {
    def common = [
        cleanupScheduledJobsOpt: [type: "bool", value: false],
        cleanupChildDevicesOpt: [type: "bool", value: false],
        cleanupCurrentStatesOpt: [type: "bool", value: false],
        cleanupStateVariablesOpt: [type: "bool", value: false],
        continueIfFirmwareCommandFails: [type: "bool", value: false],
        skipWholeCycleAtTarget: [type: "bool", value: true],
        firmwareMaxWaitMinutes: [type: "number", value: 30],
        firmwarePollSeconds: [type: "number", value: 30],
        firmwarePostUpdateSettleSeconds: [type: "number", value: 90]
    ]
    return [
        inovelli: common + [
            runFirmwareUpdateOpt: [type: "bool", value: true],
            firmwareProbeOpt: [type: "bool", value: true],
            firmwareProbeIntervalMinutes: [type: "number", value: 5],
            firmwareMinWaitMinutes: [type: "number", value: 3],
            getInfoVerificationMode: [type: "enum", value: "changed"],
            runInitializeOpt: [type: "bool", value: true],
            runConfigureOpt: [type: "bool", value: true],
            runConfigureNoArgOpt: [type: "bool", value: false],
            runRefreshAllOpt: [type: "bool", value: true],
            runRefreshOpt: [type: "bool", value: false]
        ],
        otherZigbee: common + [
            runFirmwareUpdateOpt: [type: "bool", value: true],
            firmwareProbeOpt: [type: "bool", value: false],
            firmwareMinWaitMinutes: [type: "number", value: 5],
            getInfoVerificationMode: [type: "enum", value: "accepted"],
            runInitializeOpt: [type: "bool", value: false],
            runConfigureOpt: [type: "bool", value: false],
            runConfigureNoArgOpt: [type: "bool", value: true],
            runRefreshAllOpt: [type: "bool", value: false],
            runRefreshOpt: [type: "bool", value: true]
        ],
        exchangeOnly: common + [
            runFirmwareUpdateOpt: [type: "bool", value: false],
            getInfoVerificationMode: [type: "enum", value: "accepted"],
            runInitializeOpt: [type: "bool", value: false],
            runConfigureOpt: [type: "bool", value: false],
            runConfigureNoArgOpt: [type: "bool", value: true],
            runRefreshAllOpt: [type: "bool", value: false],
            runRefreshOpt: [type: "bool", value: true]
        ]
    ]
}

def applyProfilePreset(String profile) {
    def preset = profilePresets()[profile]
    if (!preset) return false
    preset.each { name, spec ->
        app.updateSetting(name.toString(), [type: spec.type, value: spec.value])
    }
    state.appliedProfile = profile
    log.info "Applied operating profile preset '${profile}' (${preset.size()} options)."
    return true
}

// Applies a preset only when the selection changes, so later manual edits are kept.
def applyProfileIfChanged() {
    def profile = appProfile?.toString()
    if (!profile || profile == state.appliedProfile?.toString()) return null
    if (profile == "custom") {
        state.appliedProfile = profile
        return null
    }
    return applyProfilePreset(profile) ? profile : null
}

def cleanupPlanText(Map q) {
    def o = q?.cleanupOptions ?: [:]
    def names = []
    if (o.scheduledJobs == true) names << "deleteAllScheduledJobs"
    if (o.childDevices == true) names << "deleteAllChildDevices"
    if (o.currentStates == true) names << "deleteAllCurrentStates"
    if (o.stateVariables == true) names << "deleteAllStates"
    return names ? names.join(", ") + ", then " : ""
}

def readinessCleanupText() {
    def names = []
    if (cleanupScheduledJobsOpt == true) names << "delete scheduled jobs"
    if (cleanupChildDevicesOpt == true) names << "delete child devices"
    if (cleanupCurrentStatesOpt == true) names << "delete current states"
    if (cleanupStateVariablesOpt == true) names << "delete state variables"
    return names ? names.join(", ") + ", then " : "no cleanup; "
}

def nowFormatted() {
    def tz = location.timeZone ?: TimeZone.getDefault()
    return new Date().format("yyyy-MM-dd HH:mm:ss", tz)
}

def normalizePath(String path) {
    if (!path) return "/"
    def p = path.trim()

    // Hubitat's Groovy sandbox may reject java.net.URL, so parse simple
    // absolute URLs with string operations instead of new URL(...).
    if (p.toLowerCase().startsWith("http://") || p.toLowerCase().startsWith("https://")) {
        int schemePos = p.indexOf("://")
        int pathStart = schemePos >= 0 ? p.indexOf("/", schemePos + 3) : -1
        p = pathStart >= 0 ? p.substring(pathStart) : "/"
    }

    int queryPos = p.indexOf("?")
    if (queryPos >= 0) p = p.substring(0, queryPos)

    int fragmentPos = p.indexOf("#")
    if (fragmentPos >= 0) p = p.substring(0, fragmentPos)

    if (!p.startsWith("/")) p = "/" + p
    return p ?: "/"
}

def getAttr(String tagHtml, String attrName) {
    if (!tagHtml || !attrName) return null
    def quoted = (tagHtml =~ /(?is)\b${java.util.regex.Pattern.quote(attrName)}\s*=\s*(["'])(.*?)\1/)
    if (quoted.find()) return htmlUnescape(quoted.group(2))
    def unquoted = (tagHtml =~ /(?is)\b${java.util.regex.Pattern.quote(attrName)}\s*=\s*([^\s>]+)/)
    if (unquoted.find()) return htmlUnescape(unquoted.group(1))
    return null
}

def findSelectedOption(String selectHtml, boolean returnMap = false) {
    if (!selectHtml) return returnMap ? null : null
    def options = []
    def matcher = (selectHtml =~ /(?is)<option\b[^>]*>.*?<\/option>/)
    while (matcher.find()) {
        def optionHtml = matcher.group(0)
        def value = getAttr(optionHtml, "value")
        def textValue = htmlUnescape(stripTags(optionHtml)).trim()
        def isSelected = optionHtml ==~ /(?is).*?\bselected(?:\s*=\s*(?:["']selected["']|selected))?\b.*?/
        options << [value: value ?: textValue, text: textValue, selected: isSelected]
    }
    def chosen = options.find { it.selected } ?: (options ? options[0] : null)
    if (returnMap) return chosen
    return chosen?.value
}

def stripTags(String html) {
    if (html == null) return ""
    return html.replaceAll(/(?is)<[^>]*>/, "")
}

def htmlUnescape(value) {
    if (value == null) return ""
    return value.toString()
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
}

def htmlEscape(value) {
    if (value == null) return ""
    return value.toString()
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}

def normalizeDriverText(value) {
    return htmlUnescape(value)
        ?.replaceAll(/\s+/, " ")
        ?.trim()
        ?.toLowerCase()
}
