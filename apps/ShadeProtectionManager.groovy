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
 *  - The app only raises a shade it lowered itself today. A shade someone moved by hand is left
 *    alone for the hold time.
 *  - The home's latitude and longitude come from the hub at run time and are never stored.
 */

import groovy.transform.Field
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

@Field static final String APP_VERSION = "0.1.1"
@Field static final int MAX_LOG = 100
@Field static final int OWN_TOLERANCE = 5          // percent: a shade within this of where we put it is still ours
@Field static final long SETTLE_MS = 3L * 60000L   // a shade has this long to reach a commanded position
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
        r.blackout = step5(hotGeo)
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
    subscribe(location, "systemStart", "systemStartHandler")
    runEvery15Minutes("tick")
    tick()
}

def systemStartHandler(evt) { tick() }

ZoneId hubZone() { (location?.timeZone ?: TimeZone.getDefault()).toZoneId() }

/** The home's coordinates, read from the hub (Settings > Location) each time; never stored. */
Map hubLatLon() {
    def lat = location?.latitude
    def lon = location?.longitude
    if (lat == null || lon == null) return null
    return [lat: lat as double, lon: lon as double]
}

Map envNow() {
    Map env = [depth: homeDepth(), heatFactor: heatFactor(), hot: false, cloudy: false]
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

double homeDepth() { settings.defaultDepth != null ? settings.defaultDepth as double : 1.0d }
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
    Map ll = hubLatLon()
    if (!ll) { logDebug("No location on the hub; nothing to do."); return }
    long t = now()
    Map sun = sunPosition(ll.lat as double, ll.lon as double, t)
    Map env = envNow()
    String today = Instant.ofEpochMilli(t).atZone(hubZone()).toLocalDate().toString()
    Map own = state.own ?: [:]
    Map hold = state.hold ?: [:]
    windowsList().each { Map w ->
        Map plan = planWindow(w, sun, env)
        [[w.blackoutId, "blackout", plan.blackout], [w.sheerId, "sheer", plan.sheer]].each { row ->
            String devId = row[0] as String
            if (!devId) return
            def dev = shadeById(devId)
            if (!dev) return
            int cur = toOpenPct(dev.currentValue("position"))
            Map o = own[devId] as Map
            if (movedByHand(o, cur, t)) {
                hold[devId] = t + holdMinutes() * 60000L
                own.remove(devId)
                o = null
                addLog(w.name as String, "${row[1]} moved by hand to ${cur}% open; leaving it for ${holdMinutes()} minutes")
            }
            Integer target = row[2] as Integer
            Integer move = decideMove(target, cur, o, today, hold[devId] as Long, t, moveThreshold())
            if (move == null) return
            if (!w.auto) { logDebug("Preview ${w.name} ${row[1]}: would move ${cur}% -> ${move}%"); return }
            dev.setPosition(toDevicePos(move))
            if (move == 100 && target == null) own.remove(devId)
            else own[devId] = [pos: move, t: t, day: today]
            addLog(w.name as String, "${row[1]} ${cur}% -> ${move}% open (sun ${Math.round(sun.az as double)}°, ${Math.round(sun.alt as double)}° up${env.hot ? ', hot' : ''})")
        }
    }
    hold.keySet().toList().each { k -> if ((hold[k] as long) <= t) hold.remove(k) }
    state.own = own
    state.hold = hold
}

/** Shade choices as [[id: name]], alphabetical ignoring capitals, with numbers in order (2 before 10). */
List shadeOptions() {
    List s = new ArrayList((settings.shades ?: []) as List).sort { a, b -> naturalKey(a.displayName as String) <=> naturalKey(b.displayName as String) }
    return s.collect { [(it.id as String): it.displayName as String] }
}

/** Lower-cased, with every run of digits zero-padded, so a plain string sort puts 2 before 10. */
String naturalKey(String s) {
    return (s ?: "").toLowerCase().replaceAll(/\d+/) { String d -> d.padLeft(8, "0") }
}

def shadeById(String id) { (settings.shades ?: []).find { it.id as String == id } }

/** Every configured window as a plain map, read from its w<id>_* settings. */
List windowsList() {
    return ((state.windows ?: []) as List).collect { windowFromSettings(it as String) }
}

Map windowFromSettings(String id) {
    String p = "w${id}_"
    String fp = settings["${p}facing"] as String
    Double facing = fp == "custom" ? (settings["${p}facingDeg"] != null ? settings["${p}facingDeg"] as double : null) : (fp ? fp as double : null)
    return [id: id,
            name: (settings["${p}name"] ?: "Window ${id}") as String,
            facing: facing,
            sill: settings["${p}sill"] != null ? settings["${p}sill"] as double : 24.0d,
            head: settings["${p}head"] != null ? settings["${p}head"] as double : 96.0d,
            depth: settings["${p}depth"] != null ? settings["${p}depth"] as double : null,
            ohDepth: settings["${p}ohDepth"] != null ? settings["${p}ohDepth"] as double : 0.0d,
            ohGap: settings["${p}ohGap"] != null ? settings["${p}ohGap"] as double : 0.0d,
            blackoutId: settings["${p}blackout"] as String,
            sheerId: settings["${p}sheer"] as String,
            auto: settings["${p}auto"] == true]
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
// Pages
// =====================================================================================

String fmt(Long ms) {
    Instant.ofEpochMilli(ms).atZone(hubZone()).format(DateTimeFormatter.ofPattern("EEE MMM d, h:mm a"))
}

String htmlEscape(String v) { (v ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") }

def navRow(String current) {
    section {
        [["mainPage", "Windows"], ["planPage", "Plan"], ["logPage", "Log"], ["settingsPage", "Settings"]].each { p ->
            href(name: "nav_${p[0]}", page: p[0], title: (p[0] == current ? "<b>${p[1]}</b>" : p[1]), width: 3, params: [:])
        }
    }
}

String facingText(Double f) {
    if (f == null) return "direction not set"
    String[] names = ["N", "NE", "E", "SE", "S", "SW", "W", "NW"]
    return "faces ${names[((int) Math.round(mod360(f) / 45.0d)) % 8]} (${Math.round(f)}°)"
}

String pctText(Integer pct) {
    if (pct == null) return "open"
    if (pct == 0) return "closed"
    if (pct == 100) return "open"
    return "${pct}% open"
}

/** One line per window for the main page: what the sun is doing and what the shades should be. */
String windowStatus(Map w, Map sun, Map env) {
    if (w.facing == null) return "Set which way it faces."
    if (!w.blackoutId && !w.sheerId) return "Choose its shades."
    Map plan = planWindow(w, sun, env)
    List parts = []
    if (!plan.onGlass) parts << "no sun on the glass"
    else {
        if (w.blackoutId) parts << "blackout ${pctText(plan.blackout as Integer)}"
        if (w.sheerId) parts << "sheer ${pctText(plan.sheer as Integer)}"
    }
    parts << (w.auto ? "automatic" : "preview only")
    return parts.join(" - ")
}

def mainPage(params = null) {
    if (!settings.shades) return settingsPage()
    dynamicPage(name: "mainPage", title: "Shade Protection Manager", install: true, uninstall: true) {
        navRow("mainPage")
        Map ll = hubLatLon()
        section {
            if (!ll) paragraph "<span style='color:#b00'>The hub has no location. Set it in Settings > Location and Mode, then come back.</span>"
            else {
                Map sun = sunPosition(ll.lat as double, ll.lon as double, now())
                paragraph sun.alt > 0 ? "Sun now: ${Math.round(sun.az as double)}° from north, ${Math.round(sun.alt as double)}° above the horizon." : "The sun is down."
            }
        }
        section("Windows") {
            List ws = windowsList()
            if (!ws) paragraph "No windows yet. Add one for each window you want to protect."
            Map sun = ll ? sunPosition(ll.lat as double, ll.lon as double, now()) : [az: 0, alt: -90]
            Map env = envNow()
            ws.sort { (it.name as String).toLowerCase() }.each { Map w ->
                href(name: "win_${w.id}", page: "windowPage", params: [id: w.id, n: now()], title: "<b>${htmlEscape(w.name as String)}</b> - ${facingText(w.facing as Double)}",
                     description: windowStatus(w, sun, env))
            }
            href(name: "win_new", page: "windowPage", params: [id: "new", n: now()], title: "Add a window", description: "")
        }
    }
}

def windowPage(params = null) {
    String key = params?.id ? "${params.id}|${params.n}" : null
    if (key && key != state.winEditorKey) {
        state.winEditorKey = key
        String id = params.id as String
        if (id == "new") {
            List l = (state.windows ?: []) as List
            state.winSeq = ((state.winSeq ?: 0) as int) + 1
            while (l.contains(state.winSeq as String)) state.winSeq = (state.winSeq as int) + 1
            id = state.winSeq as String
            l << id
            state.windows = l
        }
        state.winEditing = id
    }
    String id = state.winEditing as String
    if (!id || !((state.windows ?: []) as List).contains(id)) return mainPage()
    String p = "w${id}_"
    dynamicPage(name: "windowPage", title: "Window") {
        navRow("mainPage")
        section {
            input "${p}name", "text", title: "Name (for example: Living room west)", required: false, submitOnChange: true
        }
        section("Shades on this window") {
            List opts = shadeOptions()
            input "${p}blackout", "enum", title: "Blackout shade", options: opts, required: false, submitOnChange: true
            input "${p}sheer", "enum", title: "Sheer shade", options: opts, required: false, submitOnChange: true
            paragraph "With both, the sheer goes fully down while the sun is on the glass and the blackout lowers just enough to keep the sun within the allowed depth."
        }
        section("Which way the glass faces") {
            input "${p}facing", "enum", title: "Direction", options: COMPASS, required: false, submitOnChange: true
            if (settings["${p}facing"] == "custom") input "${p}facingDeg", "decimal", title: "Degrees from north (90 east, 180 south, 270 west)", range: "0..359.99", required: false, submitOnChange: true
            paragraph "To measure: stand with your back to the glass, facing out, and read the heading on your phone's compass app."
        }
        section("Window size (inches above the floor)") {
            input "${p}sill", "decimal", title: "Bottom of the glass", defaultValue: 24, range: "0..300", required: false, width: 6
            input "${p}head", "decimal", title: "Top of the glass", defaultValue: 96, range: "1..400", required: false, width: 6
            input "${p}depth", "decimal", title: "Allowed sun depth in feet (blank = home default of ${homeDepth()} ft; 0 = no sun on the floor)", range: "0..50", required: false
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
            List ws = windowsList().findAll { it.facing != null && (it.blackoutId || it.sheerId) }
            if (!ws) { paragraph "Add a window with a direction and a shade first."; return }
            paragraph planTable(ws, day, zone, ll, [depth: homeDepth(), heatFactor: heatFactor(), hot: false, cloudy: false])
            paragraph "B = blackout, S = sheer, as percent open (100 = open, 0 = closed). A dash means no sun on that glass. Assumes a clear day that is not hot."
        }
    }
}

String planTable(List ws, LocalDate day, ZoneId zone, Map ll, Map env) {
    StringBuilder sb = new StringBuilder("<table style='border-collapse:collapse;font-size:90%'><tr><th style='text-align:left;padding:2px 8px'>Time</th>")
    ws.each { sb.append("<th style='padding:2px 8px'>${htmlEscape(it.name as String)}</th>") }
    sb.append("</tr>")
    (5..20).each { int h ->
        long ms = ZonedDateTime.of(day.year, day.monthValue, day.dayOfMonth, h, 0, 0, 0, zone).toInstant().toEpochMilli()
        Map sun = sunPosition(ll.lat as double, ll.lon as double, ms)
        if ((sun.alt as double) <= 0) return
        sb.append("<tr><td style='padding:2px 8px'>${Instant.ofEpochMilli(ms).atZone(zone).format(DateTimeFormatter.ofPattern('h a'))}</td>")
        ws.each { Map w ->
            Map plan = planWindow(w, sun, env)
            String cell = "-"
            if (plan.onGlass) {
                List c = []
                if (w.blackoutId) c << "B ${plan.blackout}"
                if (w.sheerId) c << "S ${plan.sheer}"
                cell = c.join(" / ")
            }
            sb.append("<td style='text-align:center;padding:2px 8px'>${cell}</td>")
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
    dynamicPage(name: "settingsPage", title: "Settings", install: true, uninstall: true) {
        navRow("settingsPage")
        section("Shades") {
            input "shades", "capability.windowShade", title: "Shades this app may use", multiple: true, required: true, submitOnChange: true
        }
        section("Protection") {
            input "defaultDepth", "decimal", title: "Allowed sun depth in feet, for windows without their own (0 = no sun on the floor)", defaultValue: 1, range: "0..50", required: false
            input "moveThreshold", "number", title: "Move a shade only when the change is at least (percent)", defaultValue: 10, range: "5..50", required: false
            input "holdMinutes", "number", title: "After someone moves a shade by hand, leave it alone for (minutes)", defaultValue: 120, range: "0..1440", required: false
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

def removeWindow(String id) {
    List l = ((state.windows ?: []) as List).findAll { it != id }
    state.windows = l
    String p = "w${id}_"
    ["name", "blackout", "sheer", "facing", "facingDeg", "sill", "head", "depth", "ohDepth", "ohGap", "auto"].each { app.removeSetting(p + it) }
    state.winEditing = null
    addLog("app", "Removed window ${id}")
}

def appButtonHandler(String btn) {
    if (btn.startsWith("btnRemove_")) removeWindow(btn.substring("btnRemove_".length()))
    else if (btn == "btnPlan_today") state.planDate = null
    else if (btn.startsWith("btnPlan_")) state.planDate = "${Instant.ofEpochMilli(now()).atZone(hubZone()).year}-${btn.substring('btnPlan_'.length())}"
}
