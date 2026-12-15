/**
 * Shade Protection Manager
 *
 * Keeps direct sun off floors and furniture. For each window it knows which way the glass faces
 * and how tall it is; from the hub's location and the time it works out where the sun is, and
 * lowers each shade just far enough that sunlight lands no deeper into the room than allowed.
 *
 * https://github.com/admingfe/hubitat-shade-protection-manager
 * Copyright (c) 2026 Going Fast Enough LLC. MIT licence, see LICENSE.
 *
 * Rules (see docs/architecture.md):
 *  - Positions inside the app are "percent open": 100 = fully open, 0 = fully closed.
 *  - Nothing moves until a window's "Control automatically" is on; until then the app only previews.
 *  - The app only raises a shade it lowered itself today. Any shade someone moves by hand (or
 *    another rule moves) is left alone for the hold time, whether or not the app moved it before.
 *  - The home's latitude and longitude come from the hub at run time and are never stored.
 */

import groovy.transform.Field
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

@Field static final String APP_VERSION = "0.7.5"
@Field static final int MAX_LOG = 100
@Field static final int OWN_TOLERANCE = 5          // percent: a shade within this of where we put it is still ours
@Field static final long SETTLE_MS = 3L * 60000L   // a shade has this long to reach a commanded position
@Field static final long SEEN_MAX_MS = 60L * 60000L // a position seen longer ago than this says nothing about who moved it
@Field static final Map COMPASS = ["0": "N (0)", "45": "NE (45)", "90": "E (90)", "135": "SE (135)", "180": "S (180)",
                                   "225": "SW (225)", "270": "W (270)", "315": "NW (315)", "custom": "Exact degrees"]

definition(
    name: "Shade Protection Manager",
    namespace: "gfe",
    author: "GFE",
    description: "Lowers shades just enough to keep direct sun off floors and furniture",
    category: "Convenience",
    singleThreaded: true,
    iconUrl: "",
    iconX2Url: "",
    importUrl: "https://raw.githubusercontent.com/admingfe/hubitat-shade-protection-manager/main/apps/ShadeProtectionManager.groovy"
)

preferences {
    page(name: "mainPage")
    page(name: "windowPage")
    page(name: "shadesPage")
    page(name: "floorPage")
    page(name: "roomPage")
    page(name: "roomViewPage")
    page(name: "sizePage")
    page(name: "setupPage")
    page(name: "planPage")
    page(name: "logPage")
    page(name: "settingsPage")
}

// =====================================================================================
// Pure sun and shade maths: no hub calls, covered by tests/run-tests.groovy
// =====================================================================================

/**
 * Sun position (NOAA solar calculator equations). Returns [az: degrees clockwise from north,
 * alt: degrees above the horizon, refraction included]. Longitude is east-positive.
 */
Map sunPosition(double lat, double lon, long ms) {
    double jd = ms / 86400000.0d + 2440587.5d
    double t = (jd - 2451545.0d) / 36525.0d
    double l0 = mod360(280.46646d + t * (36000.76983d + t * 0.0003032d))
    double m = 357.52911d + t * (35999.05029d - 0.0001537d * t)
    double e = 0.016708634d - t * (0.000042037d + 0.0000001267d * t)
    double c = Math.sin(rad(m)) * (1.914602d - t * (0.004817d + 0.000014d * t)) +
        Math.sin(rad(2 * m)) * (0.019993d - 0.000101d * t) + Math.sin(rad(3 * m)) * 0.000289d
    double omega = 125.04d - 1934.136d * t
    double lambda = l0 + c - 0.00569d - 0.00478d * Math.sin(rad(omega))
    double eps0 = 23.0d + (26.0d + (21.448d - t * (46.815d + t * (0.00059d - t * 0.001813d))) / 60.0d) / 60.0d
    double eps = eps0 + 0.00256d * Math.cos(rad(omega))
    double decl = Math.asin(Math.sin(rad(eps)) * Math.sin(rad(lambda)))
    double y = Math.pow(Math.tan(rad(eps / 2)), 2)
    double eot = 4 * deg(y * Math.sin(2 * rad(l0)) - 2 * e * Math.sin(rad(m)) +
        4 * e * y * Math.sin(rad(m)) * Math.cos(2 * rad(l0)) -
        0.5d * y * y * Math.sin(4 * rad(l0)) - 1.25d * e * e * Math.sin(2 * rad(m)))
    double utcMin = (((ms % 86400000L) + 86400000L) % 86400000L) / 60000.0d
    double tst = utcMin + eot + 4 * lon
    double ha = tst / 4.0d - 180.0d
    while (ha < -180) ha += 360
    while (ha > 180) ha -= 360
    double latR = rad(lat)
    double cosZen = Math.sin(latR) * Math.sin(decl) + Math.cos(latR) * Math.cos(decl) * Math.cos(rad(ha))
    double zen = Math.acos(Math.max(-1.0d, Math.min(1.0d, cosZen)))
    double alt = 90.0d - deg(zen)
    double azDen = Math.cos(latR) * Math.sin(zen)
    double az
    if (Math.abs(azDen) < 1e-9) az = lat > 0 ? 180.0d : 0.0d
    else {
        double a = deg(Math.acos(Math.max(-1.0d, Math.min(1.0d, (Math.sin(latR) * Math.cos(zen) - Math.sin(decl)) / azDen))))
        az = ha > 0 ? mod360(a + 180.0d) : mod360(540.0d - a)
    }
    return [az: az, alt: alt + refraction(alt)]
}

/** Atmospheric refraction in degrees (NOAA approximation): the sun looks a little higher than it is. */
double refraction(double alt) {
    if (alt > 85) return 0.0d
    double te = Math.tan(rad(alt))
    double r
    if (alt > 5) r = 58.1d / te - 0.07d / Math.pow(te, 3) + 0.000086d / Math.pow(te, 5)
    else if (alt > -0.575d) r = 1735 + alt * (-518.2d + alt * (103.4d + alt * (-12.79d + alt * 0.711d)))
    else r = -20.774d / te
    return r / 3600.0d
}

double rad(double d) { d * Math.PI / 180.0d }
double deg(double r) { r * 180.0d / Math.PI }
double mod360(double d) { double x = d % 360.0d; return x < 0 ? x + 360.0d : x }

/** Signed difference sun azimuth minus window facing, in -180..180. */
double azDiff(double sunAz, double facing) {
    double d = mod360(sunAz - facing)
    return d > 180 ? d - 360 : d
}

/**
 * The profile angle: the sun's height as seen in a vertical slice straight out from the window.
 * null when the sun is down or behind the wall (not on the glass).
 */
Double profileAngle(Map sun, double facing) {
    double alt = sun.alt as double
    double d = azDiff(sun.az as double, facing)
    if (alt <= 0 || Math.abs(d) >= 90) return null
    return deg(Math.atan(Math.tan(rad(alt)) / Math.cos(rad(d))))
}

/**
 * Percent open (100 = open) that keeps direct sun within depthFt of the window, for a window
 * [sill:, head:] (inches above the floor) with an optional overhang [ohDepth:, ohGap:] (inches;
 * the gap is from the top of the glass up to the overhang's edge).
 * null when the sun does not reach the glass at all.
 */
Integer openPercentFor(Map w, Map sun, double depthFt) {
    Double p = profileAngle(sun, (w.facing ?: 0) as double)
    if (p == null) return null
    double tanP = Math.tan(rad(p))
    double sill = (w.sill ?: 0) as double
    double head = (w.head ?: 0) as double
    if (head <= sill) return null
    double litTop = head
    double oh = (w.ohDepth ?: 0) as double
    if (oh > 0) litTop = Math.min(head, head + ((w.ohGap ?: 0) as double) - oh * tanP)
    if (litTop <= sill) return null                       // the overhang shades all of the glass
    double allowedTop = depthFt * 12.0d * tanP            // light entering below this lands within depthFt
    if (allowedTop >= litTop) return 100
    if (allowedTop <= sill) return 0
    return (int) Math.floor((allowedTop - sill) / (head - sill) * 100.0d)
}

/** Sunset (the sun's apparent centre on the horizon) on the local day containing dayMs; null if it never sets. */
Long sunsetMs(double lat, double lon, long dayMs, ZoneId zone) {
    LocalDate d = Instant.ofEpochMilli(dayMs).atZone(zone).toLocalDate()
    long lo = ZonedDateTime.of(d.year, d.monthValue, d.dayOfMonth, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
    long hi = lo
    int steps = 0
    while ((sunPosition(lat, lon, hi).alt as double) > 0) {
        lo = hi
        hi += 10L * 60000L
        if (++steps > 72) return null
    }
    while (hi - lo > 1000L) {
        long mid = (long) ((lo + hi) / 2)
        if ((sunPosition(lat, lon, mid).alt as double) > 0) lo = mid else hi = mid
    }
    return hi
}

/** Rounded down to steps of 5 so the shades do not chase every small change. */
int step5(int pct) { Math.max(0, Math.min(100, ((int) (pct / 5)) * 5)) }

/**
 * What each shade of a window should do now. Returns [onGlass: bool, blackout: Integer, sheer: Integer];
 * a null position means "no sun to keep out" (the app may release a shade it lowered).
 * env: [depth: home default feet, hot: bool, heatFactor: 0..1, cloudy: bool]
 */
Map planWindow(Map w, Map sun, Map env) {
    double depth = (w.depth != null ? w.depth : (env.depth ?: 0)) as double
    Integer geo = env.cloudy ? null : openPercentFor(w, sun, depth)
    boolean onGlass = geo != null
    Map r = [onGlass: onGlass, blackout: null, sheer: null]
    if (!onGlass) return r
    Integer hotGeo = env.hot ? openPercentFor(w, sun, depth * ((env.heatFactor != null ? env.heatFactor : 0.5d) as double)) : geo
    boolean hasB = w.blackoutId as boolean
    boolean hasS = w.sheerId as boolean
    if (hasB && hasS) {
        r.sheer = 0                       // sheer fully down while the sun is on the glass
        // The sheer filters what gets through, so the blackout need not close all the way.
        // On hot days the floor scales down with the depth, so the blackout can still close further.
        double hf = env.hot ? ((env.heatFactor != null ? env.heatFactor : 0.5d) as double) : 1.0d
        r.blackout = Math.max(step5(hotGeo), step5((int) Math.round(((env.blackoutFloor ?: 0) as int) * hf)))
    } else if (hasB) {
        r.blackout = step5(hotGeo)
    } else if (hasS) {
        r.sheer = step5(geo)
    }
    return r
}

/**
 * Decide the command for one shade. Returns the percent-open to send, or null for "leave it".
 *  target:   planWindow's position, or null when there is no sun to keep out
 *  current:  the shade's percent open now
 *  own:      [pos:, t:, day:] where the app last put this shade, or null
 *  holdUntil: ms until which a hand-moved shade is left alone
 */
Integer decideMove(Integer target, int current, Map own, String today, Long holdUntil, long nowMs, int threshold) {
    if (holdUntil != null && nowMs < holdUntil) return null
    boolean owned = own != null && own.day == today && Math.abs(((own.pos ?: 0) as int) - current) <= OWN_TOLERANCE
    if (target == null) {
        // No sun on the glass: open again only what the app itself lowered today.
        return owned && current < 100 ? 100 : null
    }
    int want = owned ? target : Math.min(target, current)   // never raise a shade someone else set
    if (want == current) return null
    if (want == 0 || want == 100 || Math.abs(want - current) >= threshold) return want
    return null
}

/** True when a shade the app positioned has been moved by hand since. */
boolean movedByHand(Map own, int current, long nowMs) {
    if (own == null) return false
    if (nowMs - ((own.t ?: 0) as long) < SETTLE_MS) return false
    return Math.abs(((own.pos ?: 0) as int) - current) > OWN_TOLERANCE
}

// =====================================================================================
// Lifecycle and control loop
// =====================================================================================

def installed() { initialize() }

def updated() {
    unsubscribe()
    unschedule()
    initialize()
}

def initialize() {
    state.initVersion = APP_VERSION
    if (state.windows == null) state.windows = []
    if (state.own == null) state.own = [:]
    if (state.hold == null) state.hold = [:]
    if (state.log == null) state.log = []
    seedFloorsAndSizes()
    scheduleEveningOpen()
    if (state.depth04 == null) {
        // 1 ft was the old default and closed floor-to-ceiling glass all afternoon; 4 ft keeps rooms light.
        if (settings.defaultDepth != null && (settings.defaultDepth as double) == 1.0d) app.updateSetting("defaultDepth", [type: "decimal", value: 4])
        state.depth04 = true
    }
    migrateWindowsTo02()
    renameAutoNamedWindows()
    if (state.rooms == null) { state.rooms = []; makeRoomsFromNames() }
    subscribe(location, "systemStart", "systemStartHandler")
    subscribe(location, "mode", "modeHandler")
    runEvery15Minutes("tick")
    tick()
}

def systemStartHandler(evt) { scheduleEveningOpen(); tick() }
def modeHandler(evt) { tick() }

/** True when the hub's mode is one the app may move shades in (no modes chosen = every mode). */
boolean modeAllowed() {
    def m = settings.activeModes
    if (!m) return true
    List l = m instanceof Collection ? (m as List).collect { it as String } : [m as String]
    // The hub may store chosen modes by name or by id; accept either.
    def cm = null
    try { cm = location.currentMode } catch (ignored) { }
    return l.contains(location.mode as String) || (cm?.id != null && l.contains(cm.id as String))
}

/** Log once when the mode pauses or resumes the app. Returns true when it may move shades. */
boolean checkMode() {
    boolean ok = modeAllowed()
    if (!ok && !state.paused) addLog("app", "Paused: mode is ${location.mode}")
    if (ok && state.paused) addLog("app", "Resumed: mode is ${location.mode}")
    state.paused = !ok
    return ok
}

/**
 * Shades taken out of Settings: drop them from their windows, and remove a window whose every
 * shade is gone. Windows that never had a shade are kept. If no shade is chosen at all, do nothing,
 * so a glitch in the device list cannot wipe the setup.
 */
def pruneRemovedShades() {
    Set chosen = ((settings.shades ?: []) as List).collect { it.id as String } as Set
    if (!chosen) return
    ((state.windows ?: []) as List).collect { it as String }.each { String wid ->
        String name = (settings["w${wid}_name"] ?: "Window ${wid}") as String
        List refs = ["blackout", "sheer"].findAll { settings["w${wid}_${it}"] }
        List gone = refs.findAll { !chosen.contains(settings["w${wid}_${it}"] as String) }
        if (!gone) return
        if (gone.size() == refs.size()) {
            removeWindow(wid)
            addLog(name, "removed: its shade is no longer chosen in Settings")
        } else gone.each { String role ->
            app.removeSetting("w${wid}_${role}")
            addLog(name, "${role} removed: that shade is no longer chosen in Settings")
        }
    }
}

/** New code was deployed: run initialize (seeding, migration) before drawing a page from old state. */
def upgradeIfNeeded() { if (state.initVersion != APP_VERSION) initialize(); pruneRemovedShades() }

ZoneId hubZone() { (location?.timeZone ?: TimeZone.getDefault()).toZoneId() }

/** The home's coordinates, read from the hub (Settings > Location) each time; never stored. */
Map hubLatLon() {
    def lat = location?.latitude
    def lon = location?.longitude
    if (lat == null || lon == null) return null
    return [lat: lat as double, lon: lon as double]
}

Map envNow() {
    Map env = [depth: homeDepth(), heatFactor: heatFactor(), hot: false, cloudy: false, blackoutFloor: blackoutFloor()]
    if (settings.tempSensor && settings.hotAbove != null) {
        def tv = settings.tempSensor.currentValue("temperature")
        if (tv != null && (tv as double) >= (settings.hotAbove as double)) env.hot = true
    }
    if (settings.luxSensor && settings.cloudyBelow != null) {
        def lv = settings.luxSensor.currentValue("illuminance")
        if (lv != null && (lv as double) < (settings.cloudyBelow as double)) env.cloudy = true
    }
    return env
}

double homeDepth() { settings.defaultDepth != null ? settings.defaultDepth as double : 4.0d }
int blackoutFloor() { settings.blackoutFloor != null ? settings.blackoutFloor as int : 40 }
double heatFactor() { settings.heatPercent != null ? (settings.heatPercent as double) / 100.0d : 0.5d }
int moveThreshold() { settings.moveThreshold != null ? settings.moveThreshold as int : 10 }
int holdMinutes() { settings.holdMinutes != null ? settings.holdMinutes as int : 120 }

/** Hubitat's windowShade standard is 0 = closed, 100 = open; some drivers are the other way round. */
int toOpenPct(def raw) {
    int v = raw == null ? 100 : Math.round(raw as double) as int
    return settings.invertPosition ? 100 - v : v
}
int toDevicePos(int openPct) { settings.invertPosition ? 100 - openPct : openPct }

def tick() {
    if (state.initVersion != APP_VERSION) { initialize(); return }
    pruneRemovedShades()
    if (!checkMode()) return
    Map ll = hubLatLon()
    if (!ll) { logDebug("No location on the hub; nothing to do."); return }
    long t = now()
    Map sun = sunPosition(ll.lat as double, ll.lon as double, t)
    Map env = envNow()
    String today = Instant.ofEpochMilli(t).atZone(hubZone()).toLocalDate().toString()
    if (settings.openBeforeSunset) {
        Long oa = eveningOpenAt(t)
        if (oa != null && t >= oa) return   // opened for the evening: leave the shades until tomorrow
    }
    Map own = state.own ?: [:]
    Map hold = state.hold ?: [:]
    Map seen = state.seen ?: [:]
    Map moving = state.moving ?: [:]
    boolean lookAgain = false
    windowsList().each { Map w ->
        if (w.facing == null) return       // no wall yet: its direction is unknown, so never move it
        Map plan = planWindow(w, sun, env)
        [[w.blackoutId, "blackout", plan.blackout], [w.sheerId, "sheer", plan.sheer]].each { row ->
            String devId = row[0] as String
            if (!devId) return
            def dev = shadeById(devId)
            if (!dev) return
            // A shade that still says opening or closing has no trustworthy position. If it has said so
            // for longer than any move takes, its final report was lost: ask it, and look again soon.
            String ws = dev.currentValue("windowShade") as String
            if (ws == "opening" || ws == "closing") {
                long since = (moving[devId] ?: (stateDateMs(dev, "windowShade") ?: t)) as long
                moving[devId] = since
                if (t - since >= SETTLE_MS) {
                    try { dev.refresh() } catch (e) { log.warn "${w.name} ${row[1]}: refresh failed: ${e}" }
                    moving.remove(devId)
                    seen.remove(devId)          // the real position is news, not a hand move
                    lookAgain = true
                    addLog(w.name as String, "${row[1]} still says ${ws} since ${Instant.ofEpochMilli(since).atZone(hubZone()).format(DateTimeFormatter.ofPattern('h:mm a'))}; asking it where it really is")
                }
                return
            }
            moving.remove(devId)
            int cur = toOpenPct(dev.currentValue("position"))
            Map o = own[devId] as Map
            if (movedByHand(o, cur, t)) {
                hold[devId] = t + holdMinutes() * 60000L
                own.remove(devId)
                o = null
                addLog(w.name as String, "${row[1]} moved by hand to ${cur}% open; leaving it for ${holdMinutes()} minutes")
            } else if (w.auto && changedElsewhere(o, seen[devId] as Map, cur, today, t)) {
                hold[devId] = t + holdMinutes() * 60000L
                addLog(w.name as String, "${row[1]} moved by hand to ${cur}% open; leaving it for ${holdMinutes()} minutes")
            }
            seen[devId] = [pos: cur, t: t]
            Integer target = row[2] as Integer
            Integer move = decideMove(target, cur, o, today, hold[devId] as Long, t, moveThreshold())
            if (move == null) return
            if (!w.auto) { logDebug("Preview ${w.name} ${row[1]}: would move ${cur}% -> ${move}%"); return }
            dev.setPosition(toDevicePos(move))
            seen[devId] = [pos: move, t: t, cmd: true]
            if (move == 100 && target == null) own.remove(devId)
            else own[devId] = [pos: move, t: t, day: today]
            addLog(w.name as String, "${row[1]} ${cur}% -> ${move}% open (sun ${Math.round(sun.az as double)}°, ${Math.round(sun.alt as double)}° up${env.hot ? ', hot' : ''})")
        }
    }
    hold.keySet().toList().each { k -> if ((hold[k] as long) <= t) hold.remove(k) }
    state.own = own
    state.hold = hold
    state.seen = seen
    state.moving = moving
    if (lookAgain) runIn(60, "tick")
}

/** When a device attribute last changed, if the hub says; null when it cannot. */
Long stateDateMs(def dev, String attr) {
    try { def st = dev.currentState(attr); return st?.date ? (st.date as Date).time : null } catch (e) { return null }
}

/**
 * True when a shade the app does not own today has moved since the app last looked at it.
 * The first look, and a move the app itself sent that may still be travelling, do not count.
 */
boolean changedElsewhere(Map own, Map seen, int current, String today, long nowMs) {
    if (own != null && own.day == today) return false          // owned: movedByHand covers it
    if (seen == null) return false
    if (nowMs - ((seen.t ?: 0) as long) > SEEN_MAX_MS) return false   // not watched since: cannot tell who moved it
    if (seen.cmd && nowMs - ((seen.t ?: 0) as long) < SETTLE_MS) return false
    return Math.abs(((seen.pos ?: 0) as int) - current) > OWN_TOLERANCE
}


// =====================================================================================
// House, floors, window sizes, windows
// =====================================================================================

/** Lower-cased, with every run of digits zero-padded, so a plain string sort puts 2 before 10. */
String naturalKey(String s) {
    return (s ?: "").toLowerCase().replaceAll(/\d+/) { String d -> d.padLeft(8, "0") }
}

String compassName(double d) {
    String[] names = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
    return names[((int) Math.round(mod360(d) / 45.0d)) % 8]
}

/** The direction the front of the house faces (Settings > House); west if not set. */
double houseFront() {
    String f = settings.houseFront as String
    if (f == "custom") return settings.houseFrontDeg != null ? settings.houseFrontDeg as double : 270.0d
    return f ? f as double : 270.0d
}

/** The house's four walls: [key: "0".."3", deg:, label: "W wall (270)"], front first, going clockwise. */
List wallDirections(double front) {
    return (0..3).collect { int k ->
        double d = mod360(front + 90.0d * k)
        [key: k as String, deg: d, label: "${compassName(d)} wall (${Math.round(d)})"]
    }
}

/** "sheer" or "blackout", guessed from a shade's name. */
String guessRole(String name) {
    String n = (name ?: "").toLowerCase()
    if (n.contains("sheer") || n.contains("shear") || n =~ /\bshr\b/) return "sheer"
    return "blackout"
}

List floorIds() { ((state.floors ?: []) as List).collect { it as String } }
List sizeIds() { ((state.sizes ?: []) as List).collect { it as String } }
String floorName(String id) { (settings["f${id}_name"] ?: "Floor ${id}") as String }
String sizeName(String id) { (settings["z${id}_name"] ?: "Size ${id}") as String }
List roomIds() { ((state.rooms ?: []) as List).collect { it as String } }
String roomName(String id) { (settings["r${id}_name"] ?: "Room ${id}") as String }
String roomFloor(String id) { settings["r${id}_floor"] as String }
/** Rooms on a floor, in name order. */
List roomsOn(String floor) { roomIds().findAll { roomFloor(it) == floor }.sort { naturalKey(roomName(it)) } }

@Field static final String PLACE_TAIL = /(?i)^(north|south|east|west|n|s|e|w|ne|nw|se|sw|window|windows|\d+)$/

/** The room a window name points to: the name without trailing directions, numbers or "window". */
String roomNameFromWindow(String name) {
    List t = (name ?: "").trim().split(/\s+/).findAll { it } as List
    while (t && (t[-1] as String) ==~ PLACE_TAIL) t.remove(t.size() - 1)
    return t ? t.join(" ") : null
}

/** A window's label inside its room: the name without the words it shares with the room's name. */
String shortLabel(String name, String room) {
    List w = (name ?: "").trim().split(/\s+/).findAll { it } as List
    List r = (room ?: "").trim().split(/\s+/).findAll { it } as List
    int i = 0
    while (i < w.size() && i < r.size() && (w[i] as String).equalsIgnoreCase(r[i] as String)) i++
    if (i == 0 || i == w.size()) return name
    String rest = w.subList(i, w.size()).join(" ")
    return rest ==~ /\d+/ ? "Window ${rest}" : rest
}

String newId(String listKey, String seqKey) {
    List l = ((state[listKey] ?: []) as List).collect { it as String }
    int seq = ((state[seqKey] ?: 0) as int) + 1
    while (l.contains(seq as String)) seq++
    state[seqKey] = seq
    l << (seq as String)
    state[listKey] = l
    return seq as String
}

/** Put each window that has no room into the room its name points to, on its floor; make rooms as needed. */
int makeRoomsFromNames() {
    int n = 0
    ((state.windows ?: []) as List).each { def wid ->
        String p = "w${wid}_"
        if (settings["${p}room"] && roomIds().contains(settings["${p}room"] as String)) return
        String rn = roomNameFromWindow(settings["${p}name"] as String)
        String floor = settings["${p}floor"] as String
        if (!rn) return
        String r = roomIds().find { roomName(it).equalsIgnoreCase(rn) && roomFloor(it) == floor }
        if (!r) {
            r = newId("rooms", "roomSeq")
            app.updateSetting("r${r}_name", [type: "text", value: rn])
            if (floor) app.updateSetting("r${r}_floor", [type: "enum", value: floor])
        }
        app.updateSetting("${p}room", [type: "enum", value: r])
        n++
    }
    if (n) addLog("app", "Put ${n} window${n == 1 ? '' : 's'} into rooms by name")
    return n
}

/** First run: two floors and two window sizes to start from; the owner renames or changes them. */
def seedFloorsAndSizes() {
    if (state.sizes == null) {
        state.sizes = ["1", "2"]
        state.sizeSeq = 2
        app.updateSetting("z1_name", [type: "text", value: "Floor-to-ceiling"])
        app.updateSetting("z1_sill", [type: "decimal", value: 0])
        app.updateSetting("z1_head", [type: "decimal", value: 108])
        app.updateSetting("z2_name", [type: "text", value: "Standard"])
        app.updateSetting("z2_sill", [type: "decimal", value: 30])
        app.updateSetting("z2_head", [type: "decimal", value: 84])
    }
    if (state.floors == null) {
        state.floors = ["1", "2"]
        state.floorSeq = 2
        app.updateSetting("f1_name", [type: "text", value: "Downstairs"])
        app.updateSetting("f1_size", [type: "enum", value: "1"])
        app.updateSetting("f2_name", [type: "text", value: "Upstairs"])
        app.updateSetting("f2_size", [type: "enum", value: "2"])
    }
}

/**
 * Windows made by 0.1 had a direction and their own sill and head. Put each on the first floor,
 * on the wall matching its direction (or Exact degrees), with Own measurements. Nothing is lost.
 */
def migrateWindowsTo02() {
    if (state.migrated02) return
    String firstFloor = floorIds() ? floorIds()[0] : null
    List walls = wallDirections(houseFront())
    ((state.windows ?: []) as List).each { def wid ->
        String p = "w${wid}_"
        if (!settings["${p}floor"] && firstFloor) app.updateSetting("${p}floor", [type: "enum", value: firstFloor])
        String old = settings["${p}facing"] as String
        if (!settings["${p}wall"] && old) {
            Double f = old == "custom" ? (settings["${p}facingDeg"] != null ? settings["${p}facingDeg"] as double : null) : old as double
            Map wall = f == null ? null : walls.find { Math.abs(azDiff(it.deg as double, f)) < 0.5 } as Map
            if (wall) app.updateSetting("${p}wall", [type: "enum", value: wall.key])
            else if (f != null) {
                app.updateSetting("${p}wall", [type: "enum", value: "custom"])
                app.updateSetting("${p}facingDeg", [type: "decimal", value: f])
            }
            app.removeSetting("${p}facing")
        }
        if (!settings["${p}size"]) {
            app.updateSetting("${p}size", [type: "enum", value: "custom"])
            app.updateSetting("${p}sill", [type: "decimal", value: settings["${p}sill"] != null ? settings["${p}sill"] : 24])
            app.updateSetting("${p}head", [type: "decimal", value: settings["${p}head"] != null ? settings["${p}head"] : 96])
        }
    }
    state.migrated02 = true
}

/** When the evening opening happens on the day containing t: sunset minus the chosen minutes. */
Long eveningOpenAt(long t) {
    Map ll = hubLatLon()
    if (!ll) return null
    Long ss = sunsetMs(ll.lat as double, ll.lon as double, t, hubZone())
    if (ss == null) return null
    int m = settings.openBeforeMin != null ? settings.openBeforeMin as int : 10
    return ss - m * 60000L
}

/** The next time the shades open before sunset: today's, or tomorrow's once today's has passed. */
Long nextEveningOpen(long t) {
    Long at = eveningOpenAt(t)
    if (at == null || at <= t) at = eveningOpenAt(t + 24L * 3600000L)
    return at
}

def scheduleEveningOpen(Boolean on = null) {
    unschedule("openForEvening")
    if (!(on != null ? on : settings.openBeforeSunset)) return
    Long at = nextEveningOpen(now())
    if (at != null) runOnce(new Date(at), "openForEvening", [overwrite: true])
}

def setEveningOpen(boolean on) {
    app.updateSetting("openBeforeSunset", [type: "bool", value: on])
    scheduleEveningOpen(on)
    int m = settings.openBeforeMin != null ? settings.openBeforeMin as int : 10
    addLog("app", on ? "Open before sunset turned on (${m} minutes before)" : "Open before sunset turned off")
}

/** Open every shade of every automatic window before sunset, then wait for tomorrow. */
def openForEvening() {
    if (!settings.openBeforeSunset) return
    if (!checkMode()) { scheduleEveningOpen(); return }
    Map own = state.own ?: [:]
    Map seen = state.seen ?: [:]
    windowsList().findAll { it.auto }.each { Map w ->
        [[w.blackoutId, "blackout"], [w.sheerId, "sheer"]].each { row ->
            String devId = row[0] as String
            def dev = devId ? shadeById(devId) : null
            if (!dev) return
            own.remove(devId)
            int cur = toOpenPct(dev.currentValue("position"))
            if (cur >= 100) return
            dev.setPosition(toDevicePos(100))
            seen[devId] = [pos: 100, t: now(), cmd: true]
            addLog(w.name as String, "${row[1]} ${cur}% -> 100% open (before sunset)")
        }
    }
    state.own = own
    state.seen = seen
    scheduleEveningOpen()
}

def shadeById(String id) { (settings.shades ?: []).find { it.id as String == id } }

/** Every configured window as a plain map, read from its w<id>_* settings. */
List windowsList() {
    return ((state.windows ?: []) as List).collect { windowFromSettings(it as String) }
}

/** Windows in display order: by floor (in floor order), then by name with numbers in order. */
List windowsSorted() {
    List fl = floorIds()
    return windowsList().sort { a, b ->
        int fa = fl.indexOf(a.floor); int fb = fl.indexOf(b.floor)
        if (fa < 0) fa = 9999
        if (fb < 0) fb = 9999
        if (fa != fb) return fa <=> fb
        String ra = a.room ? naturalKey(roomName(a.room as String)) : "~"
        String rb = b.room ? naturalKey(roomName(b.room as String)) : "~"
        ra != rb ? ra <=> rb : naturalKey(a.name as String) <=> naturalKey(b.name as String)
    }
}

Map windowFromSettings(String id) {
    String p = "w${id}_"
    // Direction: from the wall, or exact degrees; 0.1's own direction setting until migrated.
    String wall = settings["${p}wall"] as String
    Double facing = null
    if (wall == "custom") facing = settings["${p}facingDeg"] != null ? settings["${p}facingDeg"] as double : null
    else if (wall) facing = mod360(houseFront() + 90.0d * (wall as int))
    else {
        String fp = settings["${p}facing"] as String
        if (fp == "custom") facing = settings["${p}facingDeg"] != null ? settings["${p}facingDeg"] as double : null
        else if (fp) facing = fp as double
    }
    // Size: a named size, or own measurements.
    String size = settings["${p}size"] as String
    boolean named = size && size != "custom" && sizeIds().contains(size)
    double sill = named ? numSetting("z${size}_sill", 0) : numSetting("${p}sill", 24)
    double head = named ? numSetting("z${size}_head", 96) : numSetting("${p}head", 96)
    String room = settings["${p}room"] as String
    if (room && !roomIds().contains(room)) room = null
    return [id: id,
            name: (settings["${p}name"] ?: "Window ${id}") as String,
            room: room,
            floor: room ? roomFloor(room) : settings["${p}floor"] as String,
            wall: wall,
            facing: facing,
            size: size,
            sizeSet: size != null,
            sill: sill,
            head: head,
            depth: settings["${p}depth"] != null ? settings["${p}depth"] as double : null,
            ohDepth: numSetting("${p}ohDepth", 0),
            ohGap: numSetting("${p}ohGap", 0),
            blackoutId: settings["${p}blackout"] as String,
            sheerId: settings["${p}sheer"] as String,
            auto: settings["${p}auto"] == true]
}

double numSetting(String k, double dflt) { settings[k] != null ? settings[k] as double : dflt }

/** Device id -> [window id, role] for every shade on a window. */
Map shadeUse() {
    Map m = [:]
    windowsList().each { Map w ->
        if (w.blackoutId) m[w.blackoutId] = [win: w.id, role: "blackout"]
        if (w.sheerId) m[w.sheerId] = [win: w.id, role: "sheer"]
    }
    return m
}

/** Shades chosen in Settings, sorted naturally by name. */
List shadesSorted() {
    return new ArrayList((settings.shades ?: []) as List).sort { a, b -> naturalKey(a.displayName as String) <=> naturalKey(b.displayName as String) }
}

/** Shade choices for one window: shades on no other window, as [[id: name]] sorted naturally. */
List shadeOptions(String forWindow = null) {
    Map use = shadeUse()
    return shadesSorted().findAll { s -> Map u = use[s.id as String] as Map; !u || u.win == forWindow }
                         .collect { [(it.id as String): it.displayName as String] }
}

/**
 * Put a shade on a window as the role its name suggests, or the other role if that one is taken.
 * Returns null on success, or why it could not.
 */
String assignShade(String devId, String winId) {
    def dev = shadeById(devId)
    if (!dev || !((state.windows ?: []) as List).contains(winId)) return "That shade or window no longer exists."
    Map w = windowFromSettings(winId)
    String role = guessRole(dev.displayName as String)
    String other = role == "sheer" ? "blackout" : "sheer"
    String taken = w["${role}Id"] as String
    if (taken && taken != devId) {
        if (w["${other}Id"] && w["${other}Id"] != devId) return "${w.name} already has a blackout and a sheer."
        role = other
    }
    app.updateSetting("w${winId}_${role}", [type: "enum", value: devId])
    addLog(w.name as String, "${dev.displayName} added as the ${role}")
    return null
}

def addLog(String who, String msg) {
    List l = (state.log ?: []) as List
    l.add(0, [t: now(), who: who, msg: msg])
    while (l.size() > MAX_LOG) l.remove(l.size() - 1)
    state.log = l
    log.info "${who}: ${msg}"
}

def logDebug(String msg) { if (settings.logEnable) log.debug msg }

// =====================================================================================
// Page helpers
// =====================================================================================

String fmt(Long ms) {
    Instant.ofEpochMilli(ms).atZone(hubZone()).format(DateTimeFormatter.ofPattern("EEE MMM d, h:mm a"))
}

String htmlEscape(String v) { (v ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;") }

def navRow(String current) {
    section {
        [["mainPage", "Windows"], ["shadesPage", "Shades"], ["planPage", "Plan"], ["logPage", "Log"], ["settingsPage", "Settings"]].each { p ->
            href(name: "nav_${p[0]}", page: p[0], title: (p[0] == current ? "<b>${p[1]}</b>" : p[1]), width: 2, params: [:])
        }
    }
}

def setNotice(String text, boolean error) { state.notice = [text: text, error: error, at: now()] }

def noticeSection() {
    Map n = state.notice as Map
    if (!n || now() - ((n.at ?: 0) as long) >= 15000L) return
    String style = n.error ? "background:rgba(229,57,53,0.18);border-left:4px solid #e53935;color:#e53935" : "background:rgba(46,125,50,0.2);border-left:4px solid #2e7d32"
    section { paragraph "<div style='${style};padding:6px 10px'><b>${htmlEscape(n.text as String)}</b></div>" }
}

Map sunNow() {
    Map ll = hubLatLon()
    return ll ? sunPosition(ll.lat as double, ll.lon as double, now()) : [az: 0.0d, alt: -90.0d]
}

String pctText(Integer pct) {
    if (pct == null || pct == 100) return "open"
    if (pct == 0) return "closed"
    return "${pct}% open"
}

String wallText(Map w) {
    if (w.facing == null) return null
    if (w.wall && w.wall != "custom") return wallDirections(houseFront())[(w.wall as int)].label as String
    return "${compassName(w.facing as double)} (${Math.round(w.facing as double)})"
}

String sizeText(Map w) {
    if (w.size && w.size != "custom" && sizeIds().contains(w.size)) return sizeName(w.size as String)
    if (!w.sizeSet) return null
    return "${fmtNum(w.sill as double)} to ${fmtNum(w.head as double)} in"
}

String fmtNum(double d) { d == Math.floor(d) ? "${(long) d}" : "${d}" }

String shadeName(String id) {
    def d = id ? shadeById(id) : null
    return d ? d.displayName as String : null
}

/** A window card's text: where it is, its shades, what it should do now, and what is missing. */
String windowSummary(Map w, Map sun, Map env) {
    List lines = []
    List where = []
    String wt = wallText(w)
    String st = sizeText(w)
    where << (wt ?: "<span style='color:#e53935'>Needs a wall</span>")
    where << (st ?: "<span style='color:#e53935'>Needs a size</span>")
    lines << where.join(" - ")
    if (!w.blackoutId && !w.sheerId) lines << "<span style='color:#e53935'>No shades</span>"
    else {
        List sh = []
        if (w.blackoutId) sh << "Blackout: ${htmlEscape(shadeName(w.blackoutId as String) ?: 'missing')}"
        if (w.sheerId) sh << "Sheer: ${htmlEscape(shadeName(w.sheerId as String) ?: 'missing')}"
        lines << sh.join("<br>")
    }
    if (w.facing != null && (w.blackoutId || w.sheerId)) {
        Map plan = planWindow(w, sun, env)
        String now
        if (!plan.onGlass) now = "No sun on the glass"
        else {
            List n = []
            if (w.blackoutId) n << "blackout ${pctText(plan.blackout as Integer)}"
            if (w.sheerId) n << "sheer ${pctText(plan.sheer as Integer)}"
            now = "<span style='color:#c60'>Sun on the glass</span>: " + n.join(", ")
        }
        lines << now + " - " + (w.auto ? "<b>automatic</b>" : "preview")
    }
    return lines.join("<br>")
}

/**
 * A simple drawing of one floor, north at the top: the house box, each window as a label on its
 * wall (orange when the sun is on its glass now), and an arrow toward the sun when it is up.
 */
String floorSvg(List ws, Map sun, Map env) {
    Map bySide = [0: [], 1: [], 2: [], 3: []]
    ws.findAll { it.facing != null }.each { Map w -> bySide[((int) Math.round(mod360(w.facing as double) / 90.0d)) % 4] << w }
    // Full names: side-wall labels sit outside the box at their full width; top and bottom labels
    // alternate between two rows when one row is too tight. Only names over MAX_LABEL are cut.
    int sideMax = Math.max((bySide[1] as List).size(), (bySide[3] as List).size())
    int bw = 320
    int bh = Math.max(180, (sideMax + 1) * 26)
    int westW = ((bySide[3] as List).collect { labelWidth(it.name as String) }.max() ?: 0) as int
    int eastW = ((bySide[1] as List).collect { labelWidth(it.name as String) }.max() ?: 0) as int
    int topRows = rowsNeeded(bySide[0] as List, bw), botRows = rowsNeeded(bySide[2] as List, bw)
    int x0 = Math.max(30, westW + 20)
    int y0 = 34 + topRows * 24
    int width = x0 + bw + Math.max(30, eastW + 20)
    int height = y0 + bh + 20 + botRows * 24
    int midX = x0 + (int) (bw / 2), midY = y0 + (int) (bh / 2)
    StringBuilder sb = new StringBuilder("<svg viewBox='0 0 ${width} ${height}' style='width:100%;max-width:${Math.max(520, width)}px;font-family:sans-serif;font-size:12px'>")
    sb.append("<rect x='${x0}' y='${y0}' width='${bw}' height='${bh}' fill='#f4f1ea' stroke='#666' stroke-width='2'/>")
    sb.append("<text x='${midX}' y='14' text-anchor='middle' fill='#888'>N</text>")
    if ((sun.alt as double) > 0) {
        double a = rad(sun.az as double)
        int r = (int) (Math.min(bw, bh) / 2) - 12
        int ex = midX + (int) Math.round(Math.sin(a) * r), ey = midY - (int) Math.round(Math.cos(a) * r)
        sb.append("<line x1='${midX}' y1='${midY}' x2='${ex}' y2='${ey}' stroke='#f0a020' stroke-width='2' stroke-dasharray='4 3'/>")
        sb.append("<circle cx='${ex}' cy='${ey}' r='9' fill='#ffcc33' stroke='#f0a020'/>")
    }
    bySide.each { int side, List list ->
        int n = list.size()
        int rows = side == 0 ? topRows : (side == 2 ? botRows : 1)
        list.eachWithIndex { Map w, int i ->
            boolean lit = (w.blackoutId || w.sheerId) && planWindow(w, sun, env).onGlass
            String fill = lit ? "#ffd7a0" : (w.blackoutId || w.sheerId ? "#dfe9f5" : "#eee")
            String label = labelText(w.name as String)
            int pw = labelWidth(w.name as String)
            double frac = (i + 1) / (double) (n + 1)
            int rx, ry, wx1, wy1, wx2, wy2   // label box corner, and the tick drawn on the wall
            if (side == 1 || side == 3) {
                int cy = y0 + (int) (bh * frac)
                rx = side == 3 ? x0 - 8 - pw : x0 + bw + 8
                ry = cy - 10
                wx1 = side == 3 ? x0 - 8 : x0 + bw; wx2 = side == 3 ? x0 : x0 + bw + 8; wy1 = cy; wy2 = cy
            } else {
                int cx = x0 + (int) (bw * frac)
                int row = rows > 1 ? i % 2 : 0
                int slot = rows > 1 ? (int) Math.floor(bw / (double) (n + 1)) * 2 - 6 : (int) Math.floor(bw / (double) (n + 1)) - 6
                if (pw > slot) { pw = Math.max(40, slot); label = cutLabel(w.name as String, pw) }
                rx = cx - (int) (pw / 2)
                ry = side == 0 ? y0 - 30 - row * 24 : y0 + bh + 10 + row * 24
                wx1 = cx; wx2 = cx
                wy1 = side == 0 ? ry + 20 : y0 + bh; wy2 = side == 0 ? y0 : ry
            }
            sb.append("<line x1='${wx1}' y1='${wy1}' x2='${wx2}' y2='${wy2}' stroke='#557'/>")
            sb.append("<rect x='${rx}' y='${ry}' width='${pw}' height='20' rx='4' fill='${fill}' stroke='#557'/>")
            sb.append("<text x='${rx + (int) (pw / 2)}' y='${ry + 14}' text-anchor='middle'>${htmlEscape(label)}</text>")
        }
    }
    sb.append("</svg>")
    return sb.toString()
}

@Field static final int MAX_LABEL = 32

String labelText(String name) { String s = name ?: ""; s.length() <= MAX_LABEL ? s : s.substring(0, MAX_LABEL - 3) + "..." }
/** Label box width for a name at 12px, capped at MAX_LABEL characters. */
int labelWidth(String name) { (int) Math.round(Math.min((name ?: "").length(), MAX_LABEL) * 6.8d + 14) }
/** The name, cut with "..." only if it does not fit the given box width. */
String cutLabel(String name, int width) {
    String s = name ?: ""
    // The inverse of labelWidth, rounded the same way, so a box sized for a name always fits it.
    int fit = Math.max(3, (int) Math.round((width - 14) / 6.8d))
    return s.length() <= fit ? s : s.substring(0, Math.max(1, fit - 3)) + "..."
}
/** Top and bottom walls: one row of labels if they fit side by side, else two staggered rows. */
int rowsNeeded(List list, int bw) {
    if (!list) return 0
    int slot = (int) Math.floor(bw / (double) (list.size() + 1)) - 6
    return list.every { labelWidth(it.name as String) <= slot } ? 1 : 2
}

// =====================================================================================
// Pages
// =====================================================================================

def mainPage(params = null) {
    upgradeIfNeeded()
    if (!settings.shades) return setupPage([step: 1, n: "first"])
    dynamicPage(name: "mainPage", title: "Shade Protection Manager", install: true, uninstall: true) {
        navRow("mainPage")
        noticeSection()
        Map ll = hubLatLon()
        Map sun = sunNow()
        Map env = envNow()
        section {
            if (!ll) paragraph "<span style='color:#e53935'>The hub has no location. Set it in Settings > Location and Mode, then come back.</span>"
            paragraph statusLine(ll, sun)
        }
        List ws = windowsSorted()
        List fl = floorIds()
        (fl + [null]).each { String fid ->
            List fws = ws.findAll { fid == null ? !fl.contains(it.floor) : it.floor == fid }
            List rooms = fid ? roomsOn(fid) : []
            List loose = fws.findAll { !it.room }
            if (fid == null && !loose) return
            section(fid ? floorName(fid) : "No floor") {
                rooms.each { String r ->
                    String rn = roomName(r)
                    List rws = fws.findAll { it.room == r }
                    href(name: "room_view_${r}", page: "roomViewPage", params: [room: r], title: "<b>${htmlEscape(rn)}</b>",
                         description: rws ? rws.collect { windowChip(it as Map, shortLabel(it.name as String, rn), sun, env) }.join("") : "No windows yet")
                }
                if (loose) href(name: "room_view_f${fid ?: 'none'}", page: "roomViewPage", params: [floor: fid ?: "none"], title: rooms ? "<b>Other windows</b>" : "<b>Windows</b>",
                                description: loose.collect { windowChip(it as Map, it.name as String, sun, env) }.join(""))
                if (fid && !rooms && !loose) href(name: "win_new_${fid}", page: "windowPage", params: [id: "new", n: now(), floor: fid], title: "+ Add a window here", description: "No windows on this floor yet.")
            }
        }
        section {
            paragraph "<span style='font-size:85%;opacity:.75'>Each icon is a shade: the dark part is how far it is closed now (blackout dark, sheer light); the orange tick is where the sun calls for it. " +
                      "Orange border = sun on the glass. Faded = preview only. Tap a room for its drawing and windows.</span>"
            int total = ((settings.shades ?: []) as List).size()
            int used = shadeUse().keySet().findAll { shadeById(it as String) }.size()
            href(name: "nav_shadesCount", page: "shadesPage", params: [:], width: 6, title: "Shades: ${used} of ${total} on windows" + (total - used ? " - <b>${total - used} not used</b>" : ""),
                 description: "Attach shades to windows")
            href(name: "nav_setup", page: "setupPage", params: [step: 1, n: now()], width: 6, title: "Quick setup", description: "Pick shades, floors, one window per shade, then walls and sizes")
            input "btnAllAuto", "button", title: "Automatic for every window", width: 4
            input "btnAllPreview", "button", title: "Preview only for every window", width: 4
            if (settings.openBeforeSunset) input "btnEveningOff", "button", title: "Stop opening before sunset", width: 4
            else input "btnEveningOn", "button", title: "Open every shade before sunset", width: 4
        }
    }
}

/** One line: mode (or paused), the sun, and what happens next. */
String statusLine(Map ll, Map sun) {
    List parts = []
    String t = Instant.ofEpochMilli(now()).atZone(hubZone()).format(DateTimeFormatter.ofPattern("h:mm a"))
    if (!modeAllowed()) {
        List am = settings.activeModes instanceof Collection ? (settings.activeModes as List) : [settings.activeModes]
        parts << "<span style='color:#e53935'><b>Paused</b>: mode is ${htmlEscape(location.mode as String)} (moves only in ${htmlEscape(am.join(', '))})</span>"
    } else parts << "<b>Active</b>" + (location.mode ? " (${htmlEscape(location.mode as String)})" : "")
    parts << t
    if (ll) parts << ((sun.alt as double) > 0 ? "sun ${compassName(sun.az as double)} ${Math.round(sun.az as double)}, ${Math.round(sun.alt as double)}&deg; up" : "sun down")
    if (settings.openBeforeSunset && ll && modeAllowed()) {
        Long eo = nextEveningOpen(now())
        if (eo) parts << "opens before sunset at ${Instant.ofEpochMilli(eo).atZone(hubZone()).format(DateTimeFormatter.ofPattern('h:mm a'))}"
    }
    int held = ((state.hold ?: [:]) as Map).count { k, v -> (v as long) > now() } as int
    if (held) parts << "${held} shade${held == 1 ? '' : 's'} on hold"
    return parts.join(" &middot; ")
}

/** A small shade icon: the closed part filled from the top, and an orange tick at the target. */
String shadeIcon(Integer open, Integer target, String kind) {
    int h = 22, w = 12
    StringBuilder sb = new StringBuilder("<svg width='${w + 6}' height='${h + 2}' viewBox='-3 -1 ${w + 6} ${h + 2}' style='vertical-align:middle'>")
    sb.append("<rect x='0' y='0' width='${w}' height='${h}' fill='#f4f4f4' stroke='#889'/>")
    if (open != null) {
        int fh = (int) Math.round(h * (100 - Math.max(0, Math.min(100, open))) / 100.0d)
        if (fh > 0) sb.append("<rect x='0' y='0' width='${w}' height='${fh}' fill='${kind == 'blackout' ? '#3b4252' : '#7f9fc4'}' stroke='#889'/>")
    } else sb.append("<text x='${(int) (w / 2)}' y='15' text-anchor='middle' font-size='11'>?</text>")
    if (target != null) {
        int ty = (int) Math.round(h * (100 - target) / 100.0d)
        sb.append("<line x1='-3' y1='${ty}' x2='${w + 3}' y2='${ty}' stroke='#f0a020' stroke-width='2'/>")
    }
    sb.append("</svg>")
    return sb.toString()
}

/** One window on the overview: its label, an icon per shade, percent open now, and badges. */
String windowChip(Map w, String label, Map sun, Map env) {
    Map plan = w.facing != null ? planWindow(w, sun, env) : [onGlass: false]
    boolean lit = plan.onGlass as boolean
    List icons = [], pcts = []
    Long holdTo = null
    [[w.blackoutId, "blackout", plan.blackout], [w.sheerId, "sheer", plan.sheer]].each { row ->
        String devId = row[0] as String
        if (!devId) return
        def dev = shadeById(devId)
        Integer cur = dev ? toOpenPct(dev.currentValue("position")) : null
        icons << shadeIcon(cur, row[2] as Integer, row[1] as String)
        pcts << (cur == null ? "?" : "${cur}")
        Long h = (state.hold ?: [:])[devId] as Long
        if (h != null && h > now()) holdTo = holdTo == null ? h : Math.max(holdTo, h)
    }
    List badges = []
    if (w.facing == null) badges << "<span style='color:#e53935'>needs a wall</span>"
    if (!icons) badges << "<span style='color:#e53935'>no shades</span>"
    if (holdTo) badges << "held to ${Instant.ofEpochMilli(holdTo).atZone(hubZone()).format(DateTimeFormatter.ofPattern('h:mm a'))}"
    if (!w.auto) badges << "preview"
    String style = "display:inline-block;margin:3px 8px 3px 0;padding:3px 7px;border-radius:7px;white-space:nowrap;" +
                   "border:2px solid ${lit ? '#f0a020' : '#8888'};background:${lit ? 'rgba(240,160,32,.14)' : 'transparent'};${w.auto ? '' : 'opacity:.55;'}"
    return "<span style='${style}'><b>${htmlEscape(label)}</b> " + icons.join("") +
           (pcts ? " <span style='font-size:85%'>${pcts.join('/')}%</span>" : "") +
           (badges ? " <span style='font-size:80%;opacity:.75'>${badges.join(', ')}</span>" : "") + "</span>"
}

/** One room (or a floor's windows without a room): its drawing and a card per window. */
def roomViewPage(params = null) {
    if (params?.room) { state.viewRoom = params.room as String; state.viewFloor = null }
    else if (params?.floor) { state.viewFloor = params.floor as String; state.viewRoom = null }
    String r = state.viewRoom as String
    if (r && !roomIds().contains(r)) r = null
    String f = r ? roomFloor(r) : state.viewFloor as String
    if (!r && !f) return mainPage()
    String rn = r ? roomName(r) : null
    Map sun = sunNow()
    Map env = envNow()
    List rws = windowsSorted().findAll { r ? it.room == r : (!it.room && (f == "none" ? !floorIds().contains(it.floor) : it.floor == f)) }
    String title = r ? "${floorIds().contains(f) ? floorName(f) + ': ' : ''}${rn}" : (f == "none" ? "Windows with no floor" : "${floorName(f)}: other windows")
    dynamicPage(name: "roomViewPage", title: title) {
        navRow("mainPage")
        noticeSection()
        section {
            if (rws) paragraph floorSvg(rws.collect { it + [name: r ? shortLabel(it.name as String, rn) : it.name] }, sun, env)
            rws.each { Map w ->
                href(name: "win_${w.id}", page: "windowPage", params: [id: w.id, n: now()], width: 4,
                     title: "<b>${htmlEscape(r ? shortLabel(w.name as String, rn) : w.name as String)}</b>", description: windowSummary(w, sun, env))
            }
            if (r) href(name: "win_new_r${r}", page: "windowPage", params: [id: "new", n: now(), floor: f, room: r], width: 4,
                        title: "+ Add a window here", description: rws ? "" : "No windows in this room yet.")
            else if (f != "none") href(name: "win_new_${f}", page: "windowPage", params: [id: "new", n: now(), floor: f], width: 4,
                                       title: "+ Add a window here", description: "")
            if (r) href(name: "room_${r}", page: "roomPage", params: [id: r, n: now()], width: 4, title: "Edit room", description: "Name, floor")
        }
    }
}

/** One-off marker logic shared by the editors: returns the id being edited, creating one for "new". */
String editorTarget(Map params, String kind, String listKey, String seqKey) {
    String key = params?.id ? "${params.id}|${params.n}" : null
    if (key && key != state["${kind}EditorKey"]) {
        state["${kind}EditorKey"] = key
        String id = params.id as String
        if (id == "new") {
            List l = ((state[listKey] ?: []) as List).collect { it as String }
            int seq = ((state[seqKey] ?: 0) as int) + 1
            while (l.contains(seq as String)) seq++
            state[seqKey] = seq
            id = seq as String
            l << id
            state[listKey] = l
            if (kind == "win" && params.room && roomIds().contains(params.room as String)) app.updateSetting("w${id}_room", [type: "enum", value: params.room as String])
            if (kind == "room" && params.floor) app.updateSetting("r${id}_floor", [type: "enum", value: params.floor as String])
            if (kind == "win" && params.floor) {
                String f = params.floor as String
                app.updateSetting("w${id}_floor", [type: "enum", value: f])
                if (settings["f${f}_size"]) app.updateSetting("w${id}_size", [type: "enum", value: settings["f${f}_size"] as String])
            }
        }
        state["${kind}Editing"] = id
    }
    String id = state["${kind}Editing"] as String
    return id && ((state[listKey] ?: []) as List).collect { it as String }.contains(id) ? id : null
}

List floorOptions() { floorIds().collect { [(it): floorName(it)] } }
/** Rooms grouped by floor, for a dropdown. */
List roomOptions() {
    List out = []
    floorIds().each { String f -> roomsOn(f).each { String r -> out << [(r): "${floorName(f)}: ${roomName(r)}"] } }
    roomIds().findAll { !floorIds().contains(roomFloor(it)) }.each { String r -> out << [(r): roomName(r)] }
    return out
}
List sizeOptions() { sizeIds().collect { String z -> [(z): "${sizeName(z)} (${fmtNum(numSetting("z${z}_sill", 0))} to ${fmtNum(numSetting("z${z}_head", 96))} in)"] } }

def windowPage(params = null) {
    String id = editorTarget(params as Map, "win", "windows", "winSeq")
    if (!id) return mainPage()
    applyCombine(id)
    String p = "w${id}_"
    dynamicPage(name: "windowPage", title: "Window") {
        navRow("mainPage")
        noticeSection()
        section {
            input "${p}name", "text", title: "Name (for example: Living room west 1)", required: false, submitOnChange: true
            List ro = roomOptions()
            if (ro) input "${p}room", "enum", title: "Room", options: ro, required: false, submitOnChange: true, width: 6
            String rm = settings["${p}room"] as String
            if (!rm || !roomIds().contains(rm)) input "${p}floor", "enum", title: "Floor", options: floorOptions(), required: false, submitOnChange: true, width: 6
        }
        section("Wall") {
            List wopts = wallDirections(houseFront()).collect { [(it.key): it.label] } + [["custom": "Exact degrees (angled or bay window)"]]
            input "${p}wall", "enum", title: "Which wall the window is on", options: wopts, required: false, submitOnChange: true
            if (settings["${p}wall"] == "custom") input "${p}facingDeg", "decimal", title: "Degrees from north the glass faces (90 east, 180 south, 270 west)", range: "0..359.99", required: false, submitOnChange: true
        }
        section("Size") {
            input "${p}size", "enum", title: "Window size", options: sizeOptions() + [["custom": "Own measurements"]], required: false, submitOnChange: true
            if (settings["${p}size"] == "custom") {
                input "${p}sill", "decimal", title: "Bottom of the glass (inches above the floor)", range: "0..300", required: false, width: 6, submitOnChange: true
                input "${p}head", "decimal", title: "Top of the glass (inches above the floor)", range: "1..400", required: false, width: 6, submitOnChange: true
            }
            input "${p}depth", "decimal", title: "Allowed sun depth in feet (blank = home default of ${fmtNum(homeDepth())} ft; 0 = no sun on the floor)", range: "0..50", required: false
        }
        section("Shades") {
            List opts = shadeOptions(id)
            input "${p}blackout", "enum", title: "Blackout", options: opts, required: false, submitOnChange: true, width: 6
            input "${p}sheer", "enum", title: "Sheer", options: opts, required: false, submitOnChange: true, width: 6
            if (settings["${p}blackout"] || settings["${p}sheer"]) input "btnSwap_${id}", "button", title: "Swap blackout and sheer"
            List combo = combineOptions(id)
            if (combo) input "${p}combine", "enum", title: "Combine with the window that has this window's other shade (that window is removed)", options: combo, required: false, submitOnChange: true
            paragraph "With both, the sheer goes fully down while the sun is on the glass and the blackout lowers just enough to keep the sun within the allowed depth."
        }
        section("Overhang (optional)") {
            paragraph "An eave or awning above the window shades the top of the glass when the sun is high."
            input "${p}ohDepth", "decimal", title: "How far it sticks out from the wall (inches)", range: "0..200", required: false, width: 6
            input "${p}ohGap", "decimal", title: "Its edge height above the top of the glass (inches)", range: "0..200", required: false, width: 6
        }
        section("Control") {
            input "${p}auto", "bool", title: "Control automatically (off = preview only; nothing moves)", defaultValue: false
            input "btnRemove_${id}", "button", title: "Remove this window"
        }
    }
}

/** Shades page: every shade, which window it is on, and a quick way to put the rest on windows. */
def shadesPage(params = null) {
    upgradeIfNeeded()
    applyQuickAssign()
    dynamicPage(name: "shadesPage", title: "Shades") {
        navRow("shadesPage")
        noticeSection()
        Map use = shadeUse()
        List all = shadesSorted()
        List free = all.findAll { !use[it.id as String] }
        List wopts = windowsSorted().collect { Map w -> [(w.id): "${w.floor ? floorName(w.floor as String) + ' - ' : ''}${w.name}"] }
        section("Not on a window (${free.size()})") {
            if (!free) paragraph "Every shade is on a window."
            else if (!wopts) paragraph "Add a window first, on the Windows page."
            else {
                paragraph "Pick a window to put a shade on it. Names with Sheer or Shear become the sheer, anything else the blackout; swap it on the window if that is wrong."
                free.each { s -> input "assign_${s.id}", "enum", title: htmlEscape(s.displayName as String), options: wopts, required: false, submitOnChange: true, width: 6 }
            }
        }
        section("On windows (${all.size() - free.size()})") {
            List rows = all.findAll { use[it.id as String] }.collect { s ->
                Map u = use[s.id as String] as Map
                Map w = windowFromSettings(u.win as String)
                "<tr><td style='padding:2px 10px 2px 0'>${htmlEscape(s.displayName as String)}</td><td style='padding:2px 10px'>${htmlEscape((w.floor ? floorName(w.floor as String) + ' - ' : '') + w.name)}</td><td style='padding:2px 0'>${u.role}</td></tr>"
            }
            if (rows) paragraph "<table style='border-collapse:collapse'>${rows.join('')}</table>"
            else paragraph "None yet."
        }
        section {
            paragraph "Only the shades chosen in Settings appear here."
        }
    }
}

/** A Put-on-window pick arrives as a setting; apply it and clear the pick before drawing. */
def applyQuickAssign() {
    List errs = []
    int done = 0
    settings.keySet().findAll { (it as String).startsWith("assign_") }.toList().each { String k ->
        String winId = settings[k] as String
        app.removeSetting(k)
        if (!winId) return
        String err = assignShade(k.substring("assign_".length()), winId)
        if (err) errs << err else done++
    }
    if (errs) setNotice(errs.join(" "), true)
    else if (done) setNotice("Shade added to the window.", false)
}

/** Plan page: each window's shade positions hour by hour on a chosen date. */
def planPage(params = null) {
    dynamicPage(name: "planPage", title: "Plan") {
        navRow("planPage")
        Map ll = hubLatLon()
        ZoneId zone = hubZone()
        LocalDate day = state.planDate ? LocalDate.parse(state.planDate as String) : Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()
        section {
            input "btnPlan_today", "button", title: "Today", width: 3
            input "btnPlan_06-21", "button", title: "Jun 21", width: 3
            input "btnPlan_09-22", "button", title: "Sep 22", width: 3
            input "btnPlan_12-21", "button", title: "Dec 21", width: 3
        }
        section("${day.format(DateTimeFormatter.ofPattern('EEEE MMMM d, yyyy'))}") {
            if (!ll) { paragraph "The hub has no location."; return }
            List ws = windowsSorted().findAll { it.facing != null && (it.blackoutId || it.sheerId) }
            if (!ws) { paragraph "Add a window with a wall and a shade first."; return }
            paragraph planTable(ws, day, zone, ll, [depth: homeDepth(), heatFactor: heatFactor(), hot: false, cloudy: false, blackoutFloor: blackoutFloor()])
            paragraph "<span style='font-size:85%;opacity:.75'>Each icon is a shade at its planned position: the filled part is closed (blackout dark, sheer light). Orange cells have sun on the glass; empty cells have none. Hold a cell for the percentages. Assumes a clear day that is not hot.</span>"
        }
    }
}

/**
 * The day's plan as a grid: one row per window, grouped by room, and one column per hour that has
 * sun on some glass. Each cell shows a shade icon per shade at the planned position (same icons as
 * the overview); an empty cell means no sun on that glass.
 */
String planTable(List ws, LocalDate day, ZoneId zone, Map ll, Map env) {
    List hours = []
    (4..21).each { int h ->
        long ms = ZonedDateTime.of(day.year, day.monthValue, day.dayOfMonth, h, 0, 0, 0, zone).toInstant().toEpochMilli()
        Map sun = sunPosition(ll.lat as double, ll.lon as double, ms)
        if ((sun.alt as double) <= 0) return
        hours << [h: h, ms: ms, sun: sun, plans: ws.collect { planWindow(it as Map, sun, env) }]
    }
    List lit = hours.findAll { hr -> (hr.plans as List).any { it.onGlass } }
    if (lit) hours = hours.findAll { (it.h as int) >= (lit[0].h as int) && (it.h as int) <= (lit[-1].h as int) }
    String td = "padding:3px 4px;text-align:center;border-bottom:1px solid #8883"
    // Hour labels stay at the top while the rows scroll (sticky header cells need their own background).
    String sticky = "position:sticky;top:0;z-index:2;background:var(--surface-a,#fff)"
    // The hub's page card has overflow:hidden, which stops sticky from working; clip looks the same
    // but lets the header stick. The style goes away with this page.
    StringBuilder sb = new StringBuilder("<style>.app-ui-container{overflow:clip}</style><table style='border-collapse:separate;border-spacing:0;font-size:85%;white-space:nowrap'><tr><th style='${sticky}'></th>")
    hours.each { hr -> sb.append("<th style='padding:3px 4px;font-weight:normal;${sticky}'>${Instant.ofEpochMilli(hr.ms as long).atZone(zone).format(DateTimeFormatter.ofPattern('ha')).toLowerCase()}</th>") }
    sb.append("</tr>")
    String group = null
    ws.eachWithIndex { Map w, int i ->
        String rn = w.room ? roomName(w.room as String) : null
        String g = (floorIds().contains(w.floor) ? floorName(w.floor as String) : "No floor") + (rn ? ": ${rn}" : "")
        if (g != group) {
            group = g
            sb.append("<tr><td colspan='${hours.size() + 1}' style='padding:10px 4px 2px;font-weight:bold'>${htmlEscape(g)}</td></tr>")
        }
        sb.append("<tr><td style='padding:3px 8px 3px 4px;border-bottom:1px solid #8883'>${htmlEscape(rn ? shortLabel(w.name as String, rn) : w.name as String)}</td>")
        if (!hours.any { hr -> ((hr.plans as List)[i] as Map).onGlass }) {
            sb.append("<td colspan='${Math.max(1, hours.size())}' style='${td};text-align:left;font-size:90%;opacity:.6'>No direct sun today - left as is</td></tr>")
            return
        }
        hours.each { hr ->
            Map plan = (hr.plans as List)[i] as Map
            if (!plan.onGlass) { sb.append("<td style='${td}'></td>"); return }
            List icons = [], tip = []
            if (w.blackoutId) { icons << shadeIcon(plan.blackout as Integer, null, "blackout"); tip << "blackout ${plan.blackout}%" }
            if (w.sheerId) { icons << shadeIcon(plan.sheer as Integer, null, "sheer"); tip << "sheer ${plan.sheer}%" }
            sb.append("<td title='${tip.join(', ')} open' style='${td};background:rgba(240,160,32,.16)'>${icons.join('')}</td>")
        }
        sb.append("</tr>")
    }
    sb.append("</table>")
    return sb.toString()
}

def logPage(params = null) {
    dynamicPage(name: "logPage", title: "Recent shade moves") {
        navRow("logPage")
        section {
            List l = (state.log ?: []) as List
            if (!l) paragraph "Nothing yet."
            else paragraph l.collect { "${fmt(it.t as Long)} - ${htmlEscape(it.who as String)} - ${htmlEscape(it.msg as String)}" }.join("<br>")
        }
    }
}

def settingsPage(params = null) {
    upgradeIfNeeded()
    dynamicPage(name: "settingsPage", title: "Settings", install: true, uninstall: true) {
        navRow("settingsPage")
        noticeSection()
        section("Shades") {
            input "shades", "capability.windowShade", title: "Shades this app may use (choose them all; the Shades page shows which are on windows)", multiple: true, required: true, submitOnChange: true
        }
        section("House") {
            input "houseFront", "enum", title: "Which way the front of the house faces", options: COMPASS, defaultValue: "270", required: false, submitOnChange: true
            if (settings.houseFront == "custom") input "houseFrontDeg", "decimal", title: "Degrees from north (270 = west)", range: "0..359.99", required: false, submitOnChange: true
            paragraph "Walls: " + wallDirections(houseFront()).collect { it.label }.join(", ") + ". A window on a wall faces that way. To measure: stand with your back to the front wall, facing out, and read your phone's compass."
        }
        section("Floors") {
            floorIds().each { String f ->
                int n = windowsList().count { it.floor == f } as int
                href(name: "floor_${f}", page: "floorPage", params: [id: f, n: now()], width: 4, title: htmlEscape(floorName(f)),
                     description: "${n} window${n == 1 ? '' : 's'}" + (settings["f${f}_size"] && sizeIds().contains(settings["f${f}_size"] as String) ? " - usually ${htmlEscape(sizeName(settings["f${f}_size"] as String))}" : ""))
            }
            href(name: "floor_new", page: "floorPage", params: [id: "new", n: now()], width: 4, title: "+ Add a floor", description: "")
        }
        section("Rooms") {
            (floorIds() + [null]).each { String f ->
                List rs = f ? roomsOn(f) : roomIds().findAll { !floorIds().contains(roomFloor(it)) }
                rs.each { String r ->
                    int n = windowsList().count { it.room == r } as int
                    href(name: "room_${r}", page: "roomPage", params: [id: r, n: now()], width: 4, title: htmlEscape(roomName(r)),
                         description: "${f ? htmlEscape(floorName(f)) : 'No floor'} - ${n} window${n == 1 ? '' : 's'}")
                }
            }
            href(name: "room_new", page: "roomPage", params: [id: "new", n: now(), floor: floorIds() ? floorIds()[0] : null], width: 4, title: "+ Add a room", description: "")
            input "btnRoomsFromNames", "button", title: "Put windows without a room into rooms, by their names"
        }
        section("Window sizes") {
            sizeIds().each { String z ->
                int n = windowsList().count { it.size == z } as int
                href(name: "size_${z}", page: "sizePage", params: [id: z, n: now()], width: 4, title: htmlEscape(sizeName(z)),
                     description: "${fmtNum(numSetting("z${z}_sill", 0))} to ${fmtNum(numSetting("z${z}_head", 96))} in - ${n} window${n == 1 ? '' : 's'}")
            }
            href(name: "size_new", page: "sizePage", params: [id: "new", n: now()], width: 4, title: "+ Add a window size", description: "")
        }
        section("When") {
            input "activeModes", "mode", title: "Only move shades when the mode is (blank = any mode)", multiple: true, required: false
        }
        section("Protection") {
            input "defaultDepth", "decimal", title: "Allowed sun depth in feet, for windows without their own (0 = no sun on the floor)", defaultValue: 4, range: "0..50", required: false
            input "blackoutFloor", "number", title: "Where a window has a sheer too: while the sheer is down, never close the blackout below (percent open)", defaultValue: 40, range: "0..100", required: false
            input "moveThreshold", "number", title: "Move a shade only when the change is at least (percent)", defaultValue: 10, range: "5..50", required: false
            input "holdMinutes", "number", title: "After someone moves a shade by hand, leave it alone for (minutes)", defaultValue: 120, range: "0..1440", required: false
        }
        section("Evening") {
            input "openBeforeSunset", "bool", title: "Open every automatic shade before sunset", defaultValue: false, submitOnChange: true
            if (settings.openBeforeSunset) input "openBeforeMin", "number", title: "Minutes before sunset", defaultValue: 10, range: "0..120", required: false
        }
        section("Hot days (optional)") {
            input "tempSensor", "capability.temperatureMeasurement", title: "Temperature sensor (indoor or outdoor)", required: false
            input "hotAbove", "decimal", title: "Hot at or above", required: false, width: 6
            input "heatPercent", "number", title: "On hot days, allowed sun depth becomes this percent of normal", defaultValue: 50, range: "0..100", required: false, width: 6
        }
        section("Cloudy days (optional)") {
            input "luxSensor", "capability.illuminanceMeasurement", title: "Outdoor light sensor", required: false
            input "cloudyBelow", "number", title: "No direct sun below (lux)", required: false
        }
        section("Advanced") {
            input "invertPosition", "bool", title: "My shades report 100 as closed (most report 100 as open)", defaultValue: false
            input "logEnable", "bool", title: "Debug logging", defaultValue: false
            paragraph "Version ${APP_VERSION}"
        }
    }
}

def floorPage(params = null) {
    String id = editorTarget(params as Map, "floor", "floors", "floorSeq")
    if (!id) return settingsPage()
    dynamicPage(name: "floorPage", title: "Floor") {
        navRow("settingsPage")
        noticeSection()
        section {
            input "f${id}_name", "text", title: "Name", required: false, submitOnChange: true
            input "f${id}_size", "enum", title: "Usual window size (new windows on this floor start with it)", options: sizeOptions(), required: false, submitOnChange: true
            int n = windowsList().count { it.floor == id } as int
            if (n) paragraph "${n} window${n == 1 ? '' : 's'} on this floor. Move them to another floor to remove it."
            else input "btnFloorRemove_${id}", "button", title: "Remove this floor"
        }
    }
}

def roomPage(params = null) {
    String id = editorTarget(params as Map, "room", "rooms", "roomSeq")
    if (!id) return settingsPage()
    dynamicPage(name: "roomPage", title: "Room") {
        navRow("settingsPage")
        noticeSection()
        section {
            input "r${id}_name", "text", title: "Name (for example: Kitchen)", required: false, submitOnChange: true
            input "r${id}_floor", "enum", title: "Floor", options: floorOptions(), required: false, submitOnChange: true
            List ws = windowsList().findAll { it.room == id }
            if (ws) paragraph "Windows: " + ws.collect { htmlEscape(it.name as String) }.sort { naturalKey(it) }.join(", ") + ". Move them to another room to remove this one."
            else input "btnRoomRemove_${id}", "button", title: "Remove this room"
        }
    }
}

def sizePage(params = null) {
    String id = editorTarget(params as Map, "size", "sizes", "sizeSeq")
    if (!id) return settingsPage()
    dynamicPage(name: "sizePage", title: "Window size") {
        navRow("settingsPage")
        noticeSection()
        section {
            input "z${id}_name", "text", title: "Name (for example: Floor-to-ceiling)", required: false, submitOnChange: true
            input "z${id}_sill", "decimal", title: "Bottom of the glass (inches above the floor)", range: "0..300", required: false, width: 6
            input "z${id}_head", "decimal", title: "Top of the glass (inches above the floor)", range: "1..400", required: false, width: 6
            int n = windowsList().count { it.size == id } as int
            if (n) paragraph "Used by ${n} window${n == 1 ? '' : 's'}; changing it changes them all. Give them another size to remove it."
            else input "btnSizeRemove_${id}", "button", title: "Remove this size"
        }
    }
}

def removeWindow(String id) {
    List l = ((state.windows ?: []) as List).findAll { it as String != id }
    state.windows = l
    String p = "w${id}_"
    ["name", "floor", "room", "wall", "size", "combine", "blackout", "sheer", "facing", "facingDeg", "sill", "head", "depth", "ohDepth", "ohGap", "auto"].each { app.removeSetting(p + it) }
    state.winEditing = null
    addLog("app", "Removed window ${id}")
}

def removeFloor(String id) {
    if (windowsList().any { it.floor == id }) { setNotice("Move this floor's windows first.", true); return }
    if (roomIds().any { roomFloor(it) == id }) { setNotice("Move or remove this floor's rooms first.", true); return }
    state.floors = floorIds().findAll { it != id }
    ["name", "size"].each { app.removeSetting("f${id}_" + it) }
    state.floorEditing = null
    setNotice("Floor removed.", false)
}

def removeRoom(String id) {
    if (windowsList().any { it.room == id }) { setNotice("Move this room's windows first.", true); return }
    state.rooms = roomIds().findAll { it != id }
    ["name", "floor"].each { app.removeSetting("r${id}_" + it) }
    state.roomEditing = null
    setNotice("Room removed.", false)
}

def removeSize(String id) {
    if (windowsList().any { it.size == id }) { setNotice("Give its windows another size first.", true); return }
    state.sizes = sizeIds().findAll { it != id }
    ["name", "sill", "head"].each { app.removeSetting("z${id}_" + it) }
    floorIds().each { String f -> if (settings["f${f}_size"] as String == id) app.removeSetting("f${f}_size") }
    state.sizeEditing = null
    setNotice("Window size removed.", false)
}

def setAllAuto(boolean on) {
    List ids = ((state.windows ?: []) as List).collect { it as String }
    ids.each { app.updateSetting("w${it}_auto", [type: "bool", value: on]) }
    addLog("app", on ? "Automatic turned on for all ${ids.size()} windows" : "Every window set to preview only")
    setNotice(on ? "Automatic is on for every window. Windows still missing a wall are left alone." : "Every window is preview only; nothing will move.", false)
}

def swapShades(String id) {
    String b = settings["w${id}_blackout"] as String
    String s = settings["w${id}_sheer"] as String
    if (s) app.updateSetting("w${id}_blackout", [type: "enum", value: s]) else app.removeSetting("w${id}_blackout")
    if (b) app.updateSetting("w${id}_sheer", [type: "enum", value: b]) else app.removeSetting("w${id}_sheer")
}

def appButtonHandler(String btn) {
    if (btn == "btnAllAuto" || btn == "btnAllPreview") { setAllAuto(btn == "btnAllAuto"); return }
    if (btn == "btnEveningOn" || btn == "btnEveningOff") { setEveningOpen(btn == "btnEveningOn"); return }
    if (btn == "btnWizNext") { state.wizStep = wizStep() + 1; return }
    if (btn == "btnWizBack") { state.wizStep = wizStep() - 1; return }
    if (btn == "btnWizAddFloor") { addFloorQuick(); return }
    if (btn == "btnWizCreate") { int n = createWindowsFromShades(); setNotice("Added ${n} window${n == 1 ? '' : 's'}. Next: walls and sizes.", false); return }
    if (btn.startsWith("btnRemove_")) removeWindow(btn.substring("btnRemove_".length()))
    else if (btn.startsWith("btnSwap_")) swapShades(btn.substring("btnSwap_".length()))
    else if (btn.startsWith("btnFloorRemove_")) removeFloor(btn.substring("btnFloorRemove_".length()))
    else if (btn.startsWith("btnSizeRemove_")) removeSize(btn.substring("btnSizeRemove_".length()))
    else if (btn.startsWith("btnRoomRemove_")) removeRoom(btn.substring("btnRoomRemove_".length()))
    else if (btn == "btnRoomsFromNames") { int n = makeRoomsFromNames(); setNotice(n ? "Put ${n} window${n == 1 ? '' : 's'} into rooms." : "Every window whose name names a room is already in one.", false) }
    else if (btn == "btnPlan_today") state.planDate = null
    else if (btn.startsWith("btnPlan_")) state.planDate = "${Instant.ofEpochMilli(now()).atZone(hubZone()).year}-${btn.substring('btnPlan_'.length())}"
}

// =====================================================================================
// Quick setup: 1 shades, 2 floors, 3 one window per shade, 4 walls and sizes
// =====================================================================================

@Field static final List WIZ_STEPS = ["Pick shades", "Floors", "Windows", "Walls and sizes"]

int wizStep() { Math.max(1, Math.min(WIZ_STEPS.size(), (state.wizStep ?: 1) as int)) }

/** A window name from a shade name: "Kitchen West Shade" -> "Kitchen West". */
String windowNameFromShade(String shade) {
    String n = (shade ?: "").trim().replaceAll(/(?i)\s+shade$/, "")
    // The window is named for the place, not the shade type: drop BO, Blackout, Sheer, Shear, Shr.
    String place = n.replaceAll(/(?i)\b(bo|shr)(?=\d)/, "").replaceAll(/(?i)\b(bo|blackout|sheer|shear|shr)\b/, "").replaceAll(/\s+/, " ").trim()
    return place ?: (n ?: (shade ?: "Window"))
}

/** 0.3.0 named windows "<shade name> minus Shade"; rename those (and only those) to the place name. */
def renameAutoNamedWindows() {
    if (state.renamed031) return
    ((state.windows ?: []) as List).each { def wid ->
        String name = settings["w${wid}_name"] as String
        [settings["w${wid}_blackout"], settings["w${wid}_sheer"]].findAll { it }.each { def devId ->
            def dev = shadeById(devId as String)
            if (!dev || !name) return
            String old = (dev.displayName as String).trim().replaceAll(/(?i)\s+shade$/, "")
            String now = windowNameFromShade(dev.displayName as String)
            if (name == old && now != old) { app.updateSetting("w${wid}_name", [type: "text", value: now]); name = now }
        }
    }
    state.renamed031 = true
}

/** Shades chosen in Settings that are on no window, sorted naturally. */
List freeShades() {
    Map use = shadeUse()
    return shadesSorted().findAll { !use[it.id as String] }
}

/**
 * Step 3: one window per free shade, on the floor picked for it (wiz_floor_<devId>, else the first
 * floor), with that floor's usual size; the shade goes in the role its name suggests.
 */
int createWindowsFromShades() {
    List fl = floorIds()
    int made = 0
    freeShades().each { s ->
        String devId = s.id as String
        String floor = (settings["wiz_floor_${devId}"] ?: (fl ? fl[0] : null)) as String
        app.removeSetting("wiz_floor_${devId}")
        List l = ((state.windows ?: []) as List).collect { it as String }
        int seq = ((state.winSeq ?: 0) as int) + 1
        while (l.contains(seq as String)) seq++
        state.winSeq = seq
        String id = seq as String
        l << id
        state.windows = l
        app.updateSetting("w${id}_name", [type: "text", value: windowNameFromShade(s.displayName as String)])
        if (floor) {
            app.updateSetting("w${id}_floor", [type: "enum", value: floor])
            if (settings["f${floor}_size"]) app.updateSetting("w${id}_size", [type: "enum", value: settings["f${floor}_size"] as String])
        }
        app.updateSetting("w${id}_${guessRole(s.displayName as String)}", [type: "enum", value: devId])
        made++
    }
    if (made) { addLog("app", "Quick setup added ${made} window${made == 1 ? '' : 's'}, one per shade"); makeRoomsFromNames() }
    return made
}

def addFloorQuick() {
    List l = floorIds()
    int seq = ((state.floorSeq ?: 0) as int) + 1
    while (l.contains(seq as String)) seq++
    state.floorSeq = seq
    l << (seq as String)
    state.floors = l
    app.updateSetting("f${seq}_name", [type: "text", value: "Floor ${l.size()}"])
}

def setupPage(params = null) {
    upgradeIfNeeded()
    if (params?.n && params.n as String != state.wizKey as String) {   // a fresh visit starts at its step
        state.wizKey = params.n as String
        state.wizStep = (params.step ?: 1) as int
    }
    int step = wizStep()
    dynamicPage(name: "setupPage", install: true, title: "Quick setup - step ${step} of ${WIZ_STEPS.size()}: ${WIZ_STEPS[step - 1]}") {
        navRow("")
        noticeSection()
        section {
            String crumbs = (0..<WIZ_STEPS.size()).collect { int i -> i + 1 == step ? "<b>${i + 1}. ${WIZ_STEPS[i]}</b>" : "${i + 1}. ${WIZ_STEPS[i]}" }.join(" &nbsp;&gt;&nbsp; ")
            paragraph crumbs
        }
        if (step == 1) {
            section {
                input "shades", "capability.windowShade", title: "Every shade this app may use (choose them all)", multiple: true, required: false, submitOnChange: true
                paragraph "${((settings.shades ?: []) as List).size()} chosen."
            }
        } else if (step == 2) {
            section {
                paragraph "Name your floors and each one's usual window size. Windows you add on a floor start with its size."
                floorIds().each { String f ->
                    input "f${f}_name", "text", title: "Floor name", required: false, submitOnChange: true, width: 6
                    input "f${f}_size", "enum", title: "Usual window size", options: sizeOptions(), required: false, submitOnChange: true, width: 6
                }
                input "btnWizAddFloor", "button", title: "+ Add a floor"
                paragraph "Window sizes (heights of the glass) are under Settings > Window sizes."
            }
        } else if (step == 3) {
            List free = freeShades()
            section {
                if (!free) paragraph "Every shade is on a window."
                else {
                    paragraph "One window per shade, named after it. Pick each one's floor (blank = ${htmlEscape(floorIds() ? floorName(floorIds()[0]) : 'none')}). Where a window has both a blackout and a sheer, combine the two windows afterwards from either window's page."
                    free.each { s -> input "wiz_floor_${s.id}", "enum", title: htmlEscape(s.displayName as String), options: floorOptions(), required: false, submitOnChange: true, width: 4 }
                    input "btnWizCreate", "button", title: "Create ${free.size()} window${free.size() == 1 ? '' : 's'}"
                }
            }
        } else {
            section("House") {
                input "houseFront", "enum", title: "Which way the front of the house faces", options: COMPASS, defaultValue: "270", required: false, submitOnChange: true
                if (settings.houseFront == "custom") input "houseFrontDeg", "decimal", title: "Degrees from north (270 = west)", range: "0..359.99", required: false, submitOnChange: true
            }
            List wopts = wallDirections(houseFront()).collect { [(it.key): it.label] } + [["custom": "Exact degrees"]]
            List zopts = sizeOptions() + [["custom": "Own measurements"]]
            List ws = windowsSorted()
            (floorIds() + [null]).each { String fid ->
                List fws = ws.findAll { fid == null ? !floorIds().contains(it.floor) : it.floor == fid }
                if (!fws) return
                section(fid ? floorName(fid) : "No floor") {
                    fws.each { Map w ->
                        String p = "w${w.id}_"
                        input "${p}wall", "enum", title: "<b>${htmlEscape(w.name as String)}</b> wall", options: wopts, required: false, submitOnChange: true, width: 6
                        input "${p}size", "enum", title: "size", options: zopts, required: false, submitOnChange: true, width: 6
                        if (settings["${p}wall"] == "custom") input "${p}facingDeg", "decimal", title: "${htmlEscape(w.name as String)}: degrees from north", range: "0..359.99", required: false, submitOnChange: true, width: 6
                    }
                }
            }
        }
        section {
            if (step > 1) input "btnWizBack", "button", title: "Back", width: 3
            if (step < WIZ_STEPS.size()) input "btnWizNext", "button", title: "Next", width: 3
            else href(name: "wizDone", page: "mainPage", params: [:], title: "Done", description: "Back to Windows", width: 3)
        }
    }
}

// =====================================================================================
// Combine two windows (a blackout window and a sheer window that are really one)
// =====================================================================================

boolean oneShade(Map w) { ((w.blackoutId ? 1 : 0) + (w.sheerId ? 1 : 0)) == 1 }

/** Windows that could be combined into this one: each side has exactly one shade. */
List combineOptions(String id) {
    Map me = windowFromSettings(id)
    if (!oneShade(me)) return []
    return windowsSorted().findAll { Map w -> w.id != id && oneShade(w) }
                          .collect { Map w -> [(w.id): "${w.floor ? floorName(w.floor as String) + ' - ' : ''}${w.name}"] }
}

/**
 * Move the other window's only shade into this window's empty role, then remove the other window.
 * Returns null on success, or why it could not.
 */
String combineWindows(String keepId, String otherId) {
    Map keep = windowFromSettings(keepId)
    Map other = windowFromSettings(otherId)
    String shade = (other.blackoutId ?: other.sheerId) as String
    if (!shade) return "${other.name} has no shade."
    String role = keep.blackoutId ? "sheer" : "blackout"
    if (keep["${role}Id"]) return "${keep.name} already has a blackout and a sheer."
    removeWindow(otherId)
    app.updateSetting("w${keepId}_${role}", [type: "enum", value: shade])
    addLog(keep.name as String, "combined with ${other.name}; ${shadeName(shade) ?: 'its shade'} is now the ${role}")
    return null
}

def applyCombine(String id) {
    String k = "w${id}_combine"
    String other = settings[k] as String
    if (!other) return
    app.removeSetting(k)
    String err = combineWindows(id, other)
    state.winEditing = id
    setNotice(err ?: "Combined. Use Swap if the blackout and sheer are the wrong way round.", err != null)
}
