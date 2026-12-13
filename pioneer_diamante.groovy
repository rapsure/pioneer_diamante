/**
 *  pioneer-wyt: Pioneer WYT mini split IR thermostat (TCL112AC protocol)
 *
 *  A thermostat that builds the IR code for the mini split's full state and publishes it.
 *  It does not talk to any IR blaster itself. Each time the state changes it publishes the code in
 *  the "irCode" attribute (format chosen in preferences), and a Rule Machine rule passes it on:
 *
 *    Trigger:  this device, custom attribute "irCode", changed
 *    Action:   Run Custom Action on your IR blaster device, its send command, string parameter %value%
 *
 *  The event fires on every send, even when the code is the same as last time.
 *
 *  I Feel:
 *    Feed it the room temperature with setTemperature (e.g. a rule: when <sensor> temperature
 *    changes -> run custom action setTemperature(%value%) on this device). A new code is published
 *    when the whole-°C room temperature changes and every few minutes, so the unit keeps
 *    regulating on it. If no reading arrives for a while, I Feel is dropped and the unit goes
 *    back to its own sensor.
 *
 *  Protocol notes (decoded from the Pioneer °F remote):
 *    Frame 1: fixed preamble 23 CB 26 02 00 40 00 00 C0 00 00 00 00 25
 *    Frame 2: byte5 power/timer/display/eco, byte6 mode/turbo/I Feel, byte7 31-°C,
 *             byte8 fan/swingV, byte9 off timer, byte10 on timer, byte11 I Feel room °C,
 *             byte12 °F+1/swingH/cool flag, byte13 checksum
 */

import groovy.transform.Field
import groovy.json.JsonOutput

@Field static final String VERSION = "2.0.0"

metadata {
    definition(name: "pioneer-wyt", namespace: "pioneer-wyt", author: "Brian Beardall") {
        capability "Thermostat"
        capability "TemperatureMeasurement"
        capability "Actuator"
        capability "Sensor"
        capability "Refresh"

        command "setTemperature", [[name: "temperature*", type: "NUMBER", description: "Room temperature (feeds I Feel)"]]
        command "setIFeel", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "setSwingVertical", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "setSwingHorizontal", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "setDisplay", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "setEco", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "setTurbo", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "setOffTimer", [[name: "hours*", type: "NUMBER", description: "0 cancels; 0.5 to 12 hours"]]
        command "dry"
        command "fanOnly"
        command "resendState"

        attribute "iFeel", "enum", ["on", "off", "waiting"]
        attribute "swingVertical", "enum", ["on", "off"]
        attribute "swingHorizontal", "enum", ["on", "off"]
        attribute "display", "enum", ["on", "off"]
        attribute "eco", "enum", ["on", "off"]
        attribute "turbo", "enum", ["on", "off"]
        attribute "offTimer", "string"
        attribute "irFrame", "string"
        attribute "irCode", "string"
        attribute "irCodeFormat", "string"
        attribute "lastCode", "string"
    }

    preferences {
        input name: "codeFormat", type: "enum", title: "IR code format for the irCode attribute", required: true, defaultValue: "tuya",
            options: ["tuya"     : "Tuya (Zigbee/Wi-Fi IR blasters, Tuya base64)",
                      "broadlink": "Broadlink (base64, as used by Broadlink drivers and SmartIR)"]
        input name: "iFeelRefresh", type: "number", title: "I Feel: re-send every N minutes (0 = only on change)", defaultValue: 5
        input name: "iFeelTimeout", type: "number", title: "I Feel: fall back to the unit's sensor after N minutes without a room temperature (0 = never)", defaultValue: 30
        input name: "logEnable", type: "bool", title: "Debug logging (turns off after 30 min)", defaultValue: true
        input name: "txtEnable", type: "bool", title: "Description text logging", defaultValue: true
    }
}

// =====================================================================================
//  Lifecycle
// =====================================================================================

void installed() {
    boolean f = isF()
    sendEvent(name: "thermostatMode", value: "off")
    sendEvent(name: "thermostatFanMode", value: "auto")
    sendEvent(name: "thermostatOperatingState", value: "idle")
    sendEvent(name: "heatingSetpoint", value: f ? 70 : 21, unit: scaleUnit())
    sendEvent(name: "coolingSetpoint", value: f ? 74 : 23, unit: scaleUnit())
    sendEvent(name: "thermostatSetpoint", value: f ? 74 : 23, unit: scaleUnit())
    state.lastMode = "cool"
    ["swingVertical", "swingHorizontal", "eco", "turbo"].each { setFlag(it, false) }
    setFlag("display", true)
    setFlag("iFeelEnabled", false)
    sendEvent(name: "iFeel", value: "off")
    sendEvent(name: "offTimer", value: "off")
    updated()
}

void updated() {
    log.info "${device.displayName}: preferences saved (driver ${VERSION})"
    unschedule()
    sendEvent(name: "supportedThermostatModes", value: JsonOutput.toJson(["off", "heat", "cool", "auto", "dry", "fan", "emergency heat"]))
    sendEvent(name: "supportedThermostatFanModes", value: JsonOutput.toJson(["auto", "quiet", "low", "medium", "high"]))
    if (logEnable) runIn(1800, "logsOff")
    if (state.offTimerEnd && state.offTimerEnd > now()) {
        runIn(((state.offTimerEnd - now()) / 1000) as int, "offTimerExpired")
    }
    if (iFeelEnabledNow()) armIFeelWatchdog()
}

void logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
    log.info "${device.displayName}: debug logging off"
}

void refresh() { updateDerived() }

// =====================================================================================
//  Thermostat capability
// =====================================================================================

void off()           { setThermostatMode("off") }
void heat()          { setThermostatMode("heat") }
void cool()          { setThermostatMode("cool") }
void auto()          { setThermostatMode("auto") }
void dry()           { setThermostatMode("dry") }
void fanOnly()       { setThermostatMode("fan") }
void emergencyHeat() { setThermostatMode("emergency heat") }

void fanAuto()       { setThermostatFanMode("auto") }
void fanOn()         { setThermostatFanMode("high") }
void fanCirculate()  { setThermostatFanMode("low") }

void setThermostatMode(String mode) {
    mode = mode?.toLowerCase()?.trim()
    if (mode in ["fan only", "fan_only"]) mode = "fan"
    if (mode == "emergency heat") {
        setFlag("turbo", true)
        mode = "heat"
    }
    if (!(mode in ["off", "heat", "cool", "auto", "dry", "fan"])) {
        log.warn "${device.displayName}: unsupported mode '${mode}'"
        return
    }
    if (mode != "off") state.lastMode = mode
    if (mode == "off") cancelOffTimerState()
    sendEvent(name: "thermostatMode", value: mode, descriptionText: "${device.displayName} mode is ${mode}")
    if (txtEnable) log.info "${device.displayName}: mode ${mode}"
    updateDerived()
    transmit()
}

void setThermostatFanMode(String fan) {
    fan = fan?.toLowerCase()?.trim()
    Map aliases = ["on": "high", "circulate": "low", "sleep": "quiet", "night": "quiet", "med": "medium"]
    fan = aliases[fan] ?: fan
    if (!FAN_CODES.containsKey(fan)) {
        log.warn "${device.displayName}: unsupported fan mode '${fan}'"
        return
    }
    sendEvent(name: "thermostatFanMode", value: fan)
    if (txtEnable) log.info "${device.displayName}: fan ${fan}"
    transmitIfOn()
}

void setHeatingSetpoint(temp) {
    BigDecimal t = clampSetpoint(temp)
    sendEvent(name: "heatingSetpoint", value: t, unit: scaleUnit())
    if (txtEnable) log.info "${device.displayName}: heating setpoint ${t}°${location.temperatureScale}"
    updateDerived()
    if (activeMode() == "heat") transmitIfOn()
}

void setCoolingSetpoint(temp) {
    BigDecimal t = clampSetpoint(temp)
    sendEvent(name: "coolingSetpoint", value: t, unit: scaleUnit())
    if (txtEnable) log.info "${device.displayName}: cooling setpoint ${t}°${location.temperatureScale}"
    updateDerived()
    if (activeMode() != "heat") transmitIfOn()
}

void setThermostatSetpoint(temp) {
    if (activeMode() == "heat") setHeatingSetpoint(temp) else setCoolingSetpoint(temp)
}

void setSchedule(schedule) {
    log.warn "${device.displayName}: setSchedule is not supported"
}

// =====================================================================================
//  Extra features
// =====================================================================================

void setSwingVertical(String v)   { setFlag("swingVertical", v == "on"); transmitIfOn() }
void setSwingHorizontal(String v) { setFlag("swingHorizontal", v == "on"); transmitIfOn() }
void setDisplay(String v)         { setFlag("display", v == "on"); transmitIfOn() }
void setEco(String v)             { setFlag("eco", v == "on"); transmitIfOn() }
void setTurbo(String v)           { setFlag("turbo", v == "on"); transmitIfOn() }

void setOffTimer(hours) {
    BigDecimal h = (hours ?: 0) as BigDecimal
    if (h <= 0) {
        cancelOffTimerState()
        if (txtEnable) log.info "${device.displayName}: off timer cancelled"
    } else {
        int steps = Math.max(1, Math.min(36, Math.round(h * 3) as int))   // 20-minute steps, max 12 h
        state.offTimerEnd = now() + steps * 20L * 60000L
        runIn(steps * 20 * 60, "offTimerExpired")
        sendEvent(name: "offTimer", value: new Date(state.offTimerEnd as long).format("HH:mm", location.timeZone))
        if (txtEnable) log.info "${device.displayName}: off timer ${steps * 20} min"
    }
    transmitIfOn()
}

void offTimerExpired() {
    if (!state.offTimerEnd) return
    if (txtEnable) log.info "${device.displayName}: off timer finished, unit has turned itself off"
    cancelOffTimerState()
    sendEvent(name: "thermostatMode", value: "off")
    updateDerived()
    unschedule("iFeelRefreshTick")
}

private void cancelOffTimerState() {
    state.remove("offTimerEnd")
    unschedule("offTimerExpired")
    sendEvent(name: "offTimer", value: "off")
}

void resendState() { transmit() }   // publish the current state again

// =====================================================================================
//  I Feel
// =====================================================================================

void setIFeel(String v) {
    boolean on = (v == "on")
    setFlag("iFeelEnabled", on)
    if (on) {
        armIFeelWatchdog()
    } else {
        unschedule("iFeelTimedOut"); unschedule("iFeelRefreshTick")
    }
    sendEvent(name: "iFeel", value: iFeelStatus())
    if (txtEnable) log.info "${device.displayName}: I Feel ${v}"
    transmitIfOn()
}

void setTemperature(temp) {
    if (temp == null) return
    BigDecimal t = (temp as BigDecimal).setScale(1, BigDecimal.ROUND_HALF_UP)
    sendEvent(name: "temperature", value: t, unit: scaleUnit())
    state.roomTempTime = now()
    updateDerived()
    if (!flag("iFeelEnabled")) return

    armIFeelWatchdog()
    Integer roomC = roomTempC()
    boolean wasWaiting = device.currentValue("iFeel") == "waiting"
    sendEvent(name: "iFeel", value: iFeelStatus())
    if (roomC != state.lastSentRoomC || wasWaiting) {
        if (logEnable) log.debug "${device.displayName}: I Feel room temperature now ${roomC}°C, sending"
        transmitIfOn()
    }
}

void iFeelRefreshTick() {
    if (iFeelActive() && activeMode() != null && device.currentValue("thermostatMode") != "off") {
        if (logEnable) log.debug "${device.displayName}: I Feel periodic re-send"
        transmit()
    }
}

void iFeelTimedOut() {
    if (!flag("iFeelEnabled")) return
    log.warn "${device.displayName}: no room temperature for ${iFeelTimeout} min, unit falls back to its own sensor"
    sendEvent(name: "iFeel", value: "waiting")
    transmitIfOn()
}

private void armIFeelWatchdog() {
    Integer mins = (iFeelTimeout ?: 0) as Integer
    if (mins > 0) runIn(mins * 60, "iFeelTimedOut")
}

private boolean iFeelEnabledNow() { flag("iFeelEnabled") }

private boolean iFeelActive() {
    if (!flag("iFeelEnabled")) return false
    if (device.currentValue("temperature") == null || !state.roomTempTime) return false
    Integer mins = (iFeelTimeout ?: 0) as Integer
    if (mins > 0 && now() - (state.roomTempTime as long) > mins * 60000L) return false
    return true
}

private String iFeelStatus() {
    if (!flag("iFeelEnabled")) return "off"
    return iFeelActive() ? "on" : "waiting"
}

private Integer roomTempC() {
    def t = device.currentValue("temperature")
    if (t == null) return null
    BigDecimal c = isF() ? ((t as BigDecimal) - 32) / 1.8 : (t as BigDecimal)
    return Math.max(0, Math.min(50, Math.round(c as double) as int))
}

// =====================================================================================
//  Transmit
// =====================================================================================

private void transmitIfOn() {
    if (device.currentValue("thermostatMode") != "off") transmit()
}

private void transmit() {
    String mode = device.currentValue("thermostatMode") ?: "off"
    boolean power = mode != "off"
    String m = activeMode()
    Integer offMins = null
    if (power && state.offTimerEnd) {
        long remaining = (state.offTimerEnd as long) - now()
        if (remaining > 0) offMins = (int) Math.ceil(remaining / 1200000.0) * 20
    }
    boolean ifeel = power && iFeelActive()
    Integer roomC = ifeel ? roomTempC() : null

    Map p = [power        : power,
             mode         : m,
             setpoint     : activeSetpoint(m),
             fahrenheit   : isF(),
             fan          : device.currentValue("thermostatFanMode") ?: "auto",
             swingV       : flag("swingVertical"),
             swingH       : flag("swingHorizontal"),
             display      : flag("display"),
             eco          : flag("eco"),
             turbo        : flag("turbo"),
             offTimerMins : offMins,
             iFeelRoomC   : roomC]

    List<Integer> frame = buildFrame2(p)
    List<Integer> timings = buildTimings(frame)
    String frameHex = frame.collect { String.format("%02X", it) }.join(" ")
    if (logEnable) log.debug "${device.displayName}: publishing ${p} -> ${frameHex}"

    state.lastSentRoomC = roomC
    sendEvent(name: "irFrame", value: frameHex, isStateChange: true)
    sendEvent(name: "iFeel", value: iFeelStatus())
    sendEvent(name: "lastCode", value: new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone))

    String fmt = codeFormat ?: "tuya"
    String code = (fmt == "broadlink") ? bytesToB64(broadlinkIrData(timings)) : tuyaCode(timings)
    sendEvent(name: "irCodeFormat", value: fmt)
    sendEvent(name: "irCode", value: code, isStateChange: true,
              descriptionText: "${device.displayName} IR code ${frameHex}")

    unschedule("iFeelRefreshTick")
    Integer refresh = (iFeelRefresh ?: 0) as Integer
    if (ifeel && refresh > 0) runIn(refresh * 60, "iFeelRefreshTick")
}

// =====================================================================================
//  Helpers
// =====================================================================================

private boolean isF() { (location?.temperatureScale ?: "F") == "F" }
private String scaleUnit() { "°${location?.temperatureScale ?: 'F'}" }

private String activeMode() {
    String m = device.currentValue("thermostatMode")
    return (m && m != "off") ? m : (state.lastMode ?: "cool")
}

private BigDecimal activeSetpoint(String m) {
    def v = (m == "heat") ? device.currentValue("heatingSetpoint") : device.currentValue("coolingSetpoint")
    return (v ?: (isF() ? 72 : 22)) as BigDecimal
}

private BigDecimal clampSetpoint(temp) {
    BigDecimal t = (temp as BigDecimal)
    return isF() ? Math.max(61, Math.min(88, Math.round(t as double))) as BigDecimal
                 : Math.max(16, Math.min(31, Math.round(t as double))) as BigDecimal
}

private void updateDerived() {
    String m = activeMode()
    sendEvent(name: "thermostatSetpoint", value: activeSetpoint(m), unit: scaleUnit())
    String mode = device.currentValue("thermostatMode")
    def t = device.currentValue("temperature")
    String op = "idle"
    if (mode == "fan") op = "fan only"
    else if (mode != "off" && t != null) {
        BigDecimal sp = activeSetpoint(m)
        BigDecimal temp = t as BigDecimal
        if (mode == "heat" && temp < sp) op = "heating"
        if (mode in ["cool", "dry"] && temp > sp) op = "cooling"
        if (mode == "auto") op = temp < sp - 1 ? "heating" : (temp > sp + 1 ? "cooling" : "idle")
    }
    sendEvent(name: "thermostatOperatingState", value: op)
}

private void setFlag(String name, boolean on) {
    state[name] = on
    if (name != "iFeelEnabled") sendEvent(name: name, value: on ? "on" : "off")
}

private boolean flag(String name) { state[name] == true }

// ==== ENCODING (pure functions, no hub calls) ====

static byte[] toBytes(List<Integer> l) {
    byte[] b = new byte[l.size()]
    for (int i = 0; i < l.size(); i++) b[i] = (byte) (l[i] & 0xFF)
    return b
}

static String bytesToB64(List<Integer> l) { toBytes(l).encodeBase64().toString() }


@Field static final Map MODE_CODES = [heat: 1, dry: 2, cool: 3, fan: 7, auto: 8]
@Field static final Map FAN_CODES = [auto: 0, quiet: 1, low: 2, medium: 3, high: 5]
@Field static final List FRAME1 = [0x23, 0xCB, 0x26, 0x02, 0x00, 0x40, 0x00, 0x00, 0xC0, 0x00, 0x00, 0x00, 0x00, 0x25]
@Field static final int HDR_MARK = 3120
@Field static final int HDR_SPACE = 1570
@Field static final int BIT_MARK = 497
@Field static final int ONE_SPACE = 1090
@Field static final int ZERO_SPACE = 320
@Field static final int FRAME_GAP = 65535

/** °F setpoint -> [°C, +1 bit]. Each °C has a standard °F = round(C*1.8+32); the bit means "one above it". */
static List<Integer> encodeFahrenheit(int f) {
    f = Math.max(61, Math.min(88, f))
    for (int c = 31; c >= 16; c--) {
        int std = (int) Math.round(c * 1.8 + 32)
        if (std <= f) return [c, f - std]
    }
    return [16, 0]
}

static List<Integer> buildFrame2(Map p) {
    String mode = p.mode ?: "cool"
    int c, plus1
    if (p.fahrenheit) {
        def e = encodeFahrenheit(Math.round((p.setpoint ?: 72) as double) as int)
        c = e[0]; plus1 = e[1]
    } else {
        c = Math.max(16, Math.min(31, Math.round((p.setpoint ?: 22) as double) as int)); plus1 = 0
    }
    if (p.turbo && mode == "heat") { c = 31; plus1 = 0 }
    if (p.turbo && mode == "cool") { c = 16; plus1 = 0 }

    int[] b = new int[14]
    b[0] = 0x23; b[1] = 0xCB; b[2] = 0x26; b[3] = 0x01; b[4] = 0x00
    b[5] = 0x20 | (p.power ? 0x04 : 0) | (p.display == false ? 0x40 : 0) | (p.eco ? 0x80 : 0)
    b[6] = (MODE_CODES[mode] ?: 3) | (p.turbo ? 0x40 : 0)
    b[7] = 31 - c
    b[8] = (FAN_CODES[p.fan ?: "auto"] ?: 0) | (p.swingV ? 0x38 : 0)
    if (p.offTimerMins) {
        int steps = Math.max(1, Math.min(36, (int) Math.ceil((p.offTimerMins as int) / 20.0)))
        b[5] |= 0x08
        b[9] = steps << 1
    }
    if (p.iFeelRoomC != null) {
        b[6] |= 0x80
        b[11] = (p.iFeelRoomC as int) & 0xFF
    }
    b[12] = (plus1 ? 0x04 : 0) | (p.swingH ? 0x08 : 0) | (mode == "cool" ? 0x80 : 0)
    int sum = 0
    for (int i = 0; i < 13; i++) sum += b[i]
    b[13] = sum & 0xFF
    return b as List<Integer>
}

static List<Integer> frameTimings(List<Integer> frame) {
    List<Integer> t = [HDR_MARK, HDR_SPACE]
    frame.each { int v ->
        for (int i = 0; i < 8; i++) { t.add(BIT_MARK); t.add(((v >> i) & 1) ? ONE_SPACE : ZERO_SPACE) }
    }
    return t
}

/** Both frames: preamble, gap, state frame, final mark (455 values, same as the remote). */
static List<Integer> buildTimings(List<Integer> frame2) {
    List<Integer> t = frameTimings(FRAME1)
    t.add(BIT_MARK); t.add(FRAME_GAP)
    t.addAll(frameTimings(frame2))
    t.add(BIT_MARK)
    return t
}

/** Broadlink IR packet: 0x26, repeat, length, pulses in 32.84 µs ticks, end-of-signal gap. */
static List<Integer> broadlinkIrData(List<Integer> timings) {
    List<Integer> d = [0x26, 0x00, 0x00, 0x00]
    timings.each { int us ->
        int ticks = (int) (us / 32.84)
        if (ticks > 255) { d.add(0x00); d.add((ticks >> 8) & 0xFF); d.add(ticks & 0xFF) }
        else d.add(ticks)
    }
    d.add(0x00); d.add(0x0D); d.add(0x05)
    int len = d.size() - 4
    d[2] = len & 0xFF
    d[3] = (len >> 8) & 0xFF
    return d
}

/** Tuya IR code: base64 of FastLZ level-1 compressed little-endian uint16 timings. */
static String tuyaCode(List<Integer> timings) {
    List<Integer> raw = []
    timings.each { int v -> raw.add(v & 0xFF); raw.add((v >> 8) & 0xFF) }
    return toBytes(fastlzCompress(raw)).encodeBase64().toString()
}

static List<Integer> fastlzCompress(List<Integer> data) {
    int n = data.size()
    List<Integer> out = []
    List<Integer> lit = []
    Map<Integer, List<Integer>> seen = [:]
    Closure flush = {
        for (int j = 0; j < lit.size(); j += 32) {
            List<Integer> chunk = lit.subList(j, Math.min(j + 32, lit.size()))
            out.add(chunk.size() - 1); out.addAll(chunk)
        }
        lit.clear()
    }
    Closure remember = { int pos ->
        if (pos + 2 < n) {
            int key = (data[pos] << 16) | (data[pos + 1] << 8) | data[pos + 2]
            List<Integer> l = seen[key]
            if (l == null) { l = []; seen[key] = l }
            l.add(pos)
        }
    }
    int i = 0
    while (i < n) {
        int bestLen = 0, bestOff = 0
        if (i + 2 < n) {
            List<Integer> cands = seen[(data[i] << 16) | (data[i + 1] << 8) | data[i + 2]]
            if (cands) {
                int stop = Math.max(0, cands.size() - 32)
                for (int k = cands.size() - 1; k >= stop; k--) {
                    int off = i - cands[k]
                    if (off > 8192) break
                    int l = 0
                    while (i + l < n && l < 264 && data[i + l] == data[i + l - off]) l++
                    if (l > bestLen) { bestLen = l; bestOff = off }
                    if (l == 264) break
                }
            }
        }
        if (bestLen >= 3) {
            flush()
            int ln = bestLen - 2, off = bestOff - 1
            if (ln < 7) {
                out.add((ln << 5) | (off >> 8))
            } else {
                out.add((7 << 5) | (off >> 8)); out.add(ln - 7)
            }
            out.add(off & 0xFF)
            for (int q = 0; q < bestLen; q++) remember(i + q)
            i += bestLen
        } else {
            lit.add(data[i]); remember(i); i++
        }
    }
    flush()
    return out
}

// ==== END ENCODING ====
