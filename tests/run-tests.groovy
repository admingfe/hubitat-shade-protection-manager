/**
 * Test runner for apps/ShadeProtectionManager.groovy.
 *
 * Loads the app script on a stub of the Hubitat app sandbox (HubitatAppBase below), then runs
 * plain assert-based tests. No external libraries, so it runs offline with Groovy 2.5.
 *
 *   powershell -File scripts\test.ps1
 *
 * Location: downtown Los Angeles (a public landmark, not anyone's home).
 */

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.time.ZoneId
import java.time.ZonedDateTime
import org.codehaus.groovy.control.CompilerConfiguration

// ------------------------------------------------------------------------------------
// Hubitat sandbox stub
// ------------------------------------------------------------------------------------

abstract class HubitatAppBase extends Script {
    Map state = [:]
    Map settings = [:]
    long clock = 0L
    List logs = []
    List scheduled = []
    List subscriptions = []
    List rendered = []
    Map location = [timeZone: TimeZone.getTimeZone("America/Los_Angeles"), latitude: 34.0522, longitude: -118.2437, mode: "Home"]
    Map log = [
        debug: { m -> logs << "DEBUG " + m },
        info : { m -> logs << "INFO " + m },
        warn : { m -> logs << "WARN " + m },
        error: { m -> logs << "ERROR " + m }
    ]
    Map app = [
        updateSetting: { String k, v -> settings[k] = (v instanceof Map ? v.value : v) },
        removeSetting: { String k -> settings.remove(k) }
    ]

    long now() { clock }

    /** Script.setProperty writes to the binding; tests need `app.clock = x` to set the real field. */
    void setProperty(String name, Object v) {
        if (this.metaClass.hasProperty(this, name)) this.metaClass.setProperty(this, name, v)
        else super.setProperty(name, v)
    }

    def definition(Map m) {}
    def preferences(Closure c) {}
    def page(Map m) {}
    def subscribe(Object... a) { subscriptions << a.toList() }
    def unsubscribe() { subscriptions.clear() }
    def unschedule() { scheduled.clear() }
    def unschedule(String h) { scheduled.removeAll { it.handler == h } }
    def runEvery15Minutes(String h) { scheduled << [every15: h] }
    def schedule(String cron, String h) { scheduled << [cron: cron, handler: h] }
    def runOnce(Date d, String h, Map o = [:]) { scheduled.removeAll { it.handler == h }; scheduled << [at: d.time, handler: h] }
    def runIn(Number sec, String h, Map o = [:]) { scheduled.removeAll { it.handler == h }; scheduled << [at: clock + sec * 1000L, handler: h] }

    def dynamicPage(Map m, Closure c) { rendered << "page:" + m.name; c.call(); return m.name }
    def section(Closure c) { c.call() }
    def section(String t, Closure c) { c.call() }
    def section(Map m, String t, Closure c) { c.call() }
    def paragraph(Object t) { rendered << t.toString() }
    Map hrefParams = [:]
    def href(Map m) { rendered << ("href:" + m.title + " | " + (m.description ?: "")); if (m.name) hrefParams[m.name] = m.params }
    Map inputs = [:]   // input name -> its options map, so tests can check what was offered
    def input(Map m) { rendered << "input:" + m.name; inputs[m.name as String] = m }
    def input(String n, String t) { rendered << "input:" + n; inputs[n] = [type: t] }
    def input(Map m, String n, String t) { rendered << "input:" + n; inputs[n] = m + [type: t] }

    /** Hubitat persists state as JSON between executions. */
    void persist() { state = new JsonSlurper().parseText(JsonOutput.toJson(state)) as Map }
}

class FakeShade {
    String id
    String displayName
    int pos = 100                // the device's position attribute; Hubitat standard: 100 = open
    List commands = []
    String ws = null              // windowShade attribute; null = not reported
    int refreshes = 0
    Closure onRefresh = null      // what the real shade reports back when asked
    def currentValue(String attr) { attr == "position" ? pos : (attr == "windowShade" ? ws : null) }
    def refresh() { refreshes++; if (onRefresh) onRefresh.call(this) }
    // Not a property setter: the field is "pos", so named-argument construction cannot call it.
    def setPosition(def p) { commands << (p as int); pos = p as int }
}

class FakeSensor {
    Map values = [:]
    def currentValue(String attr) { values[attr] }
}

def loadApp() {
    def cfg = new CompilerConfiguration()
    cfg.scriptBaseClass = HubitatAppBase.name
    def shell = new GroovyShell(this.class.classLoader, new Binding(), cfg)
    def app = shell.parse(new File(args[0]))
    app.run()
    return app
}

// ------------------------------------------------------------------------------------
// Tiny test framework
// ------------------------------------------------------------------------------------

int passed = 0
List failures = []
def test = { String name, Closure body ->
    try {
        body.call(loadApp())
        passed++
    } catch (Throwable t) {
        failures << "FAIL ${name}: ${t.message?.readLines()?.take(12)?.join('\n    ')}"
        if (System.getenv("TEST_TRACE")) t.stackTrace.take(14).each { println "    at ${it}" }
    }
}

ZoneId LA = ZoneId.of("America/Los_Angeles")
double LAT = 34.0522d
double LON = -118.2437d
def at = { int y, int mo, int d, int h, int mi -> ZonedDateTime.of(y, mo, d, h, mi, 0, 0, LA).toInstant().toEpochMilli() }
def near = { double a, double b, double tol -> Math.abs(a - b) <= tol }

/** Scan a day minute by minute for the sun's highest point. */
def solarNoon = { app, int y, int mo, int d ->
    long best = 0L; double bestAlt = -99
    long start = at(y, mo, d, 10, 0)
    (0..<240).each { i ->
        long ms = start + i * 60000L
        double alt = app.sunPosition(LAT, LON, ms).alt as double
        if (alt > bestAlt) { bestAlt = alt; best = ms }
    }
    return [ms: best, alt: bestAlt]
}

// ------------------------------------------------------------------------------------
// Sun position against fixed astronomy (independent of the code's own formulas)
// ------------------------------------------------------------------------------------

test("summer solstice noon: sun is 90 - lat + 23.44 high, due south, about 12:55 PDT") { app ->
    Map n = solarNoon(app, 2027, 6, 21)
    assert near(n.alt as double, 90 - LAT + 23.44, 0.5)
    assert near(app.sunPosition(LAT, LON, n.ms as long).az as double, 180, 1.0)
    assert Math.abs((n.ms as long) - at(2027, 6, 21, 12, 55)) <= 3 * 60000L
}

test("winter solstice noon: sun is 90 - lat - 23.44 high, about 11:52 PST") { app ->
    Map n = solarNoon(app, 2027, 12, 21)
    assert near(n.alt as double, 90 - LAT - 23.44, 0.5)
    assert Math.abs((n.ms as long) - at(2027, 12, 21, 11, 52)) <= 3 * 60000L
}

test("equinox noon: sun is 90 - lat high") { app ->
    Map n = solarNoon(app, 2027, 3, 20)
    assert near(n.alt as double, 90 - LAT, 0.6)
}

test("summer solstice sunset is far north of west (about 299 degrees)") { app ->
    // cos(az from north) = sin(decl) / cos(lat), so the sun sets about 61 degrees from north.
    long ms = at(2027, 6, 21, 19, 0)
    while ((app.sunPosition(LAT, LON, ms).alt as double) > 0) ms += 60000L
    assert near(app.sunPosition(LAT, LON, ms).az as double, 298.7, 1.5)
    // Sunset in LA on June 21 is about 8:08 PM.
    assert Math.abs(ms - at(2027, 6, 21, 20, 8)) <= 5 * 60000L
}

test("sun is in the east in the morning, west in the afternoon, down at night") { app ->
    double am = app.sunPosition(LAT, LON, at(2027, 3, 20, 9, 0)).az as double
    double pm = app.sunPosition(LAT, LON, at(2027, 3, 20, 16, 0)).az as double
    assert am > 90 && am < 180
    assert pm > 180 && pm < 270
    assert (app.sunPosition(LAT, LON, at(2027, 3, 20, 23, 0)).alt as double) < 0
}

// ------------------------------------------------------------------------------------
// Window geometry
// ------------------------------------------------------------------------------------

Map west = [facing: 270.0d, sill: 24.0d, head: 96.0d]

test("sun behind the wall or below the horizon is not on the glass") { app ->
    assert app.profileAngle([az: 90.0d, alt: 30.0d], 270.0d) == null
    assert app.profileAngle([az: 270.0d, alt: -1.0d], 270.0d) == null
    assert app.profileAngle([az: 180.0d, alt: 30.0d], 270.0d) == null   // exactly side-on
}

test("profile angle equals altitude when the sun is straight out, and rises when oblique") { app ->
    assert near(app.profileAngle([az: 270.0d, alt: 30.0d], 270.0d) as double, 30, 1e-6)
    assert near(app.profileAngle([az: 210.0d, alt: 30.0d], 270.0d) as double, Math.toDegrees(Math.atan(Math.tan(Math.toRadians(30)) / 0.5d)), 1e-6)
}

test("sun at 45 degrees straight in: 4 ft allowed means shade bottom at 48 in, a third open") { app ->
    // tan 45 = 1, so light entering at 48 in lands 48 in from the wall. (48 - 24) / (96 - 24) = 33%.
    assert app.openPercentFor(west, [az: 270.0d, alt: 45.0d], 4.0d) == 33
}

test("a small allowed depth closes the shade; a high sun leaves it open") { app ->
    assert app.openPercentFor(west, [az: 270.0d, alt: 45.0d], 1.0d) == 0      // 12 in is below the sill
    assert app.openPercentFor(west, [az: 270.0d, alt: 80.0d], 2.0d) == 100    // 24 * tan 80 = 136 in, above the glass
}

test("an overhang that shades all the glass means no sun on it") { app ->
    Map w = west + [ohDepth: 36.0d, ohGap: 0.0d]
    // Profile 70: the eave's shadow reaches 36 * tan 70 = 99 in down from the head, below the sill.
    assert app.openPercentFor(w, [az: 270.0d, alt: 70.0d], 1.0d) == null
    assert app.openPercentFor(w, [az: 270.0d, alt: 20.0d], 1.0d) != null
}

test("rounding down to steps of 5 keeps within the allowed depth") { app ->
    assert app.step5(33) == 30
    assert app.step5(100) == 100
    assert app.step5(4) == 0
}

// ------------------------------------------------------------------------------------
// Plan per window
// ------------------------------------------------------------------------------------

Map env0 = [depth: 4.0d, heatFactor: 0.5d, hot: false, cloudy: false]
Map sun45 = [az: 270.0d, alt: 45.0d]

test("blackout and sheer: sheer fully down, blackout to the geometry") { app ->
    Map p = app.planWindow(west + [blackoutId: "1", sheerId: "2"], sun45, env0)
    assert p.onGlass
    assert p.sheer == 0
    assert p.blackout == 30
}

test("sheer only, or blackout only: that shade follows the geometry") { app ->
    assert app.planWindow(west + [sheerId: "2"], sun45, env0).sheer == 30
    assert app.planWindow(west + [blackoutId: "1"], sun45, env0).blackout == 30
}

test("hot day halves the allowed depth for the blackout") { app ->
    Map p = app.planWindow(west + [blackoutId: "1", sheerId: "2"], sun45, env0 + [hot: true])
    assert p.blackout == 0    // 2 ft at 45 degrees is 24 in, which is the sill
}

test("cloudy or no sun on the glass: nothing to keep out") { app ->
    Map w = west + [blackoutId: "1", sheerId: "2"]
    assert !app.planWindow(w, sun45, env0 + [cloudy: true]).onGlass
    Map p = app.planWindow(w, [az: 90.0d, alt: 45.0d], env0)
    assert !p.onGlass && p.blackout == null && p.sheer == null
}

test("a window's own depth overrides the home default") { app ->
    assert app.planWindow(west + [blackoutId: "1", depth: 0.0d], sun45, env0).blackout == 0
}

// ------------------------------------------------------------------------------------
// Move decisions
// ------------------------------------------------------------------------------------

String D = "2027-06-21"

test("lowers an open shade it does not own, but never raises one someone else set") { app ->
    assert app.decideMove(30, 100, null, D, null, 0L, 10) == 30
    assert app.decideMove(60, 20, null, D, null, 0L, 10) == null
}

test("raises and lowers a shade it owns, following the sun") { app ->
    Map own = [pos: 30, t: 0, day: D]
    assert app.decideMove(50, 30, own, D, null, 0L, 10) == 50
    assert app.decideMove(10, 30, own, D, null, 0L, 10) == 10
}

test("ignores small changes, except going fully open or closed") { app ->
    Map own = [pos: 30, t: 0, day: D]
    assert app.decideMove(35, 30, own, D, null, 0L, 10) == null
    assert app.decideMove(0, 5, [pos: 5, t: 0, day: D], D, null, 0L, 10) == 0
}

test("when the sun leaves the glass it reopens only what it lowered today") { app ->
    assert app.decideMove(null, 30, [pos: 30, t: 0, day: D], D, null, 0L, 10) == 100
    assert app.decideMove(null, 30, [pos: 30, t: 0, day: "2027-06-20"], D, null, 0L, 10) == null
    assert app.decideMove(null, 30, null, D, null, 0L, 10) == null
}

test("a hold stops all moves until it ends") { app ->
    assert app.decideMove(0, 100, null, D, 1000L, 999L, 10) == null
    assert app.decideMove(0, 100, null, D, 1000L, 1000L, 10) == 0
}

test("hand move detected only after the shade had time to arrive") { app ->
    Map own = [pos: 30, t: 0L]
    assert !app.movedByHand(own, 100, 60000L)
    assert app.movedByHand(own, 100, 4 * 60000L)
    assert !app.movedByHand(own, 32, 4 * 60000L)
}

// ------------------------------------------------------------------------------------
// Control loop
// ------------------------------------------------------------------------------------

def setup = { app, boolean auto ->
    FakeShade b = new FakeShade(id: "11", displayName: "Shade B")
    FakeShade s = new FakeShade(id: "12", displayName: "Shade S")
    app.settings.shades = [b, s]
    app.state.windows = ["1"]
    app.settings.w1_name = "West window"
    app.settings.w1_facing = "270"
    app.settings.w1_blackout = "11"
    app.settings.w1_sheer = "12"
    app.settings.w1_auto = auto
    app.settings.defaultDepth = 6.0d
    app.clock = at(2027, 6, 21, 17, 0)
    app.initialize()
    app.persist()
    return [b: b, s: s]
}

test("preview only: nothing moves") { app ->
    Map d = setup(app, false)
    app.tick(); app.persist()
    assert d.b.commands == [] && d.s.commands == []
}

test("automatic: a west window on a summer afternoon lowers sheer and blackout") { app ->
    Map d = setup(app, true)
    assert d.s.commands == [0]
    assert d.b.commands.size() == 1 && d.b.commands[0] < 100
    assert app.state.log.size() == 2
}

test("the blackout lowers further as the afternoon goes on, then reopens after the sun goes") { app ->
    Map d = setup(app, true)
    int first = d.b.commands[0]
    app.clock = at(2027, 6, 21, 19, 0); app.tick(); app.persist()
    assert d.b.pos <= first
    app.clock = at(2027, 6, 22, 9, 0); app.tick(); app.persist()   // next morning: sun in the east
    // The app lowered it yesterday, so it no longer owns it today: it leaves it.
    assert d.b.pos < 100
}

test("same day: reopens when the sun leaves the glass") { app ->
    Map d = setup(app, true)
    app.settings.w1_wall = "2"       // east wall (house front 270 + 180): morning sun, behind the wall after midday
    d.b.pos = 100; d.s.pos = 100; app.state.own = [:]; app.state.seen = [:]
    app.clock = at(2027, 6, 22, 8, 0); app.tick(); app.persist()
    assert d.b.pos < 100 && d.s.pos == 0
    app.clock = at(2027, 6, 22, 14, 0); app.tick(); app.persist()
    assert d.b.pos == 100 && d.s.pos == 100
}

test("a shade moved by hand is left alone for the hold time") { app ->
    Map d = setup(app, true)
    d.b.pos = 100     // someone opens it
    app.clock = app.clock + 15 * 60000L; app.tick(); app.persist()
    assert d.b.pos == 100
    assert app.state.hold["11"] != null
    assert app.state.log.any { it.msg.contains("by hand") }
    app.clock = app.clock + 121 * 60000L; app.tick(); app.persist()
    assert d.b.pos < 100
}

test("inverted shades get the position flipped") { app ->
    FakeShade b = new FakeShade(id: "11", displayName: "Shade B", pos: 0)   // 0 = open on this driver
    app.settings.shades = [b]
    app.settings.invertPosition = true
    app.state.windows = ["1"]
    app.settings.w1_facing = "270"; app.settings.w1_blackout = "11"; app.settings.w1_auto = true
    app.settings.defaultDepth = 0.0d
    app.clock = at(2027, 6, 21, 18, 0)
    app.initialize()
    assert b.commands == [100]   // fully closed on an inverted driver
}

test("hub without a location does nothing") { app ->
    Map d = setup(app, true)
    d.b.commands.clear()
    app.location = [timeZone: TimeZone.getTimeZone("America/Los_Angeles")]
    app.clock = app.clock + 60 * 60000L; app.tick()
    assert d.b.commands == []
}

test("hot day lowers the blackout further") { app ->
    Map d = setup(app, true)
    int normal = d.b.pos
    app.settings.tempSensor = new FakeSensor(values: [temperature: 95])
    app.settings.hotAbove = 85
    app.clock = app.clock + 5 * 60000L; app.tick()
    assert d.b.pos < normal
}

// ------------------------------------------------------------------------------------
// Pages
// ------------------------------------------------------------------------------------

test("every page renders, and accepts the params map the hub passes") { app ->
    setup(app, false)
    ["mainPage", "setupPage", "shadesPage", "planPage", "logPage", "settingsPage", "floorPage", "sizePage", "roomPage", "roomViewPage"].each { app."$it"([:]) }
    app.roomViewPage(app.hrefParams["room_view_f1"])
    app.windowPage(app.hrefParams["win_1"])
    assert app.rendered.contains("input:w1_wall")
}

test("shade lists on the window page are alphabetical, ignoring capitals") { app ->
    setup(app, false)
    app.settings.shades = [new FakeShade(id: "1", displayName: "Rec Room West"), new FakeShade(id: "2", displayName: "kitchen West"),
                           new FakeShade(id: "3", displayName: "Bedroom Sheer 2"), new FakeShade(id: "4", displayName: "Bedroom Sheer 10")]
    app.windowPage(app.hrefParams["win_1"] ?: [id: "1", n: 1])
    ["w1_blackout", "w1_sheer"].each { n ->
        List names = app.inputs[n].options.collect { (it as Map).values().toList()[0] }
        assert names == ["Bedroom Sheer 2", "Bedroom Sheer 10", "kitchen West", "Rec Room West"]
    }
}

test("Add a window creates one window per click, not per redraw") { app ->
    setup(app, false)
    app.roomViewPage([floor: "1"])
    Map p = app.hrefParams["win_new_1"]
    app.windowPage(p); app.persist()
    app.windowPage(p); app.persist()
    assert app.state.windows == ["1", "2"]
}

test("plan page shows a table for the chosen date") { app ->
    setup(app, false)
    app.appButtonHandler("btnPlan_06-21")
    app.rendered.clear(); app.planPage([:])
    String table = app.rendered.find { it.contains("<table") }
    assert table && table.contains("West window") && table.contains("<svg") && table.contains("blackout ")
    assert table.contains("5pm") && !table.contains("5am")        // only the hours with sun on some glass
    assert table.contains("position:sticky")                      // hour labels stay at the top
}

test("remove a window clears its settings") { app ->
    setup(app, false)
    app.appButtonHandler("btnRemove_1")
    assert app.state.windows == []
    assert !app.settings.containsKey("w1_wall") && !app.settings.containsKey("w1_floor")
}

// ------------------------------------------------------------------------------------

// ------------------------------------------------------------------------------------
// 0.2: house walls, floors, window sizes, shades page
// ------------------------------------------------------------------------------------

test("walls go clockwise from the front, labelled by compass point and degrees") { app ->
    assert app.wallDirections(270.0d).collect { it.label } == ["W wall (270)", "N wall (0)", "E wall (90)", "S wall (180)"]
    assert app.wallDirections(255.0d).collect { it.label } == ["W wall (255)", "N wall (345)", "E wall (75)", "S wall (165)"]
}

test("a window faces its wall's direction, which follows the house; exact degrees overrides") { app ->
    setup(app, false)
    app.settings.w1_wall = "1"
    assert app.windowFromSettings("1").facing == 0.0d
    app.settings.houseFront = "custom"; app.settings.houseFrontDeg = 255
    assert app.windowFromSettings("1").facing == 345.0d
    app.settings.w1_wall = "custom"; app.settings.w1_facingDeg = 200
    assert app.windowFromSettings("1").facing == 200.0d
}

test("first run adds two floors and two window sizes") { app ->
    app.initialize()
    assert app.state.floors == ["1", "2"] && app.settings.f1_name == "Downstairs" && app.settings.f2_name == "Upstairs"
    assert app.state.sizes == ["1", "2"] && app.settings.z1_name == "Floor-to-ceiling" && app.settings.z1_sill == 0 && app.settings.z1_head == 108
    app.settings.f1_name = "Ground"
    app.initialize()
    assert app.settings.f1_name == "Ground"   // seeding runs once
}

test("a named size applies to every window that uses it, and a change updates them all") { app ->
    setup(app, false)
    app.state.windows = ["1", "2"]
    app.settings.w1_size = "1"; app.settings.w2_size = "1"
    assert app.windowFromSettings("1").sill == 0.0d && app.windowFromSettings("2").head == 108.0d
    app.settings.z1_head = 120
    assert app.windowFromSettings("1").head == 120.0d && app.windowFromSettings("2").head == 120.0d
}

test("Add a window here puts it on that floor with the floor's usual size") { app ->
    setup(app, false)
    app.mainPage([:])
    app.windowPage(app.hrefParams["win_new_2"]); app.persist()
    String id = app.state.windows[-1]
    assert app.settings["w${id}_floor"] == "2" && app.settings["w${id}_size"] == "2"
}

test("opening the app after a deploy migrates before drawing") { app ->
    app.state.windows = ["1"]
    app.state.initVersion = "0.1.1"
    app.settings.shades = [new FakeShade(id: "11", displayName: "B")]
    app.settings.w1_facing = "270"; app.settings.w1_blackout = "11"
    app.clock = at(2027, 6, 21, 12, 0)
    app.mainPage([:])
    assert app.settings.w1_wall == "0" && app.rendered.contains("page:mainPage") && !app.rendered.any { it == "No floor" }
}

test("migration from 0.1 keeps each window's direction and measurements") { app ->
    app.state.windows = ["1", "2", "3"]
    app.state.initVersion = "0.1.1"
    app.settings.w1_facing = "270"; app.settings.w1_sill = 10; app.settings.w1_head = 90
    app.settings.w2_facing = "custom"; app.settings.w2_facingDeg = 250
    app.settings.w3_facing = "0"
    app.clock = at(2027, 6, 21, 12, 0)
    app.tick()     // a version change re-runs initialize, which migrates
    Map w1 = app.windowFromSettings("1"), w2 = app.windowFromSettings("2"), w3 = app.windowFromSettings("3")
    assert app.settings.w1_wall == "0" && w1.facing == 270.0d && w1.sill == 10.0d && w1.head == 90.0d && w1.size == "custom"
    assert app.settings.w2_wall == "custom" && w2.facing == 250.0d && w2.sill == 24.0d && w2.head == 96.0d
    assert app.settings.w3_wall == "1" && w3.facing == 0.0d
    assert [w1, w2, w3].every { it.floor == "1" }
    assert !app.settings.containsKey("w1_facing")
}

test("role guessed from the name") { app ->
    assert app.guessRole("Master Bedroom Shear 1 Shade") == "sheer"
    assert app.guessRole("Living sheer") == "sheer"
    assert app.guessRole("Bath SHR") == "sheer"
    assert app.guessRole("Master Bedroom BO 1 Shade") == "blackout"
    assert app.guessRole("Kitchen West Shade") == "blackout"
}

def shadeSetup = { app ->
    Map d = setup(app, false)
    app.settings.remove("w1_blackout"); app.settings.remove("w1_sheer")
    FakeShade bo = new FakeShade(id: "21", displayName: "Bedroom BO 1")
    FakeShade sh = new FakeShade(id: "22", displayName: "Bedroom Shear 1")
    FakeShade x = new FakeShade(id: "23", displayName: "Bedroom Extra")
    app.settings.shades = [d.b, d.s, bo, sh, x]
    return [bo: bo, sh: sh, x: x]
}

test("Shades page: picking a window attaches the shade in the guessed role") { app ->
    shadeSetup(app)
    app.settings.assign_22 = "1"
    app.shadesPage([:])
    assert app.settings.w1_sheer == "22" && !app.settings.containsKey("assign_22")
    app.settings.assign_21 = "1"
    app.rendered.clear(); app.shadesPage([:])
    assert app.settings.w1_blackout == "21"
    assert app.rendered.any { it.contains("Bedroom BO 1") && it.contains("blackout") }
}

test("Shades page: a taken role falls back to the other, and a full window refuses") { app ->
    shadeSetup(app)
    app.settings.w1_blackout = "21"
    app.settings.assign_23 = "1"                 // guessed blackout, taken: becomes the sheer
    app.shadesPage([:])
    assert app.settings.w1_sheer == "23"
    app.settings.assign_22 = "1"                 // both taken
    app.shadesPage([:])
    assert app.settings.w1_sheer == "23" && app.state.notice.error
}

test("a shade on one window is not offered for another, and the count shows unused shades") { app ->
    shadeSetup(app)
    app.settings.w1_blackout = "21"
    app.state.windows = ["1", "2"]
    app.settings.w2_floor = "1"
    app.windowPage([id: "2", n: 5])
    List ids = app.inputs["w2_blackout"].options.collect { (it as Map).keySet().toList()[0] }
    assert !ids.contains("21") && ids.contains("22")
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.any { it.contains("1 of 5 on windows") && it.contains("4 not used") }
}

test("swap button swaps blackout and sheer") { app ->
    Map d = setup(app, false)
    app.appButtonHandler("btnSwap_1")
    assert app.settings.w1_blackout == "12" && app.settings.w1_sheer == "11"
}

test("main page draws each floor with its windows, names escaped") { app ->
    setup(app, false)
    app.settings.w1_name = "<West> & co"
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.any { it.contains("&lt;West&gt; &amp; co") } && !app.rendered.any { it.contains("<West>") }
    app.rendered.clear(); app.roomViewPage([floor: "1"])
    String svg = app.rendered.find { it.startsWith("<svg") }
    assert svg && svg.contains("&lt;West")
    assert !svg.contains("<West>")
    assert app.rendered.any { it.startsWith("href:<b>&lt;West&gt; &amp; co</b>") && it.contains("W wall (270)") }
}

test("many windows on one wall: the drawing grows so labels do not overlap or spill out") { app ->
    List ws = (1..8).collect { [name: "W$it", facing: 270.0d, blackoutId: "1", sill: 24.0d, head: 96.0d] }
    String svg = app.floorSvg(ws, [az: 0.0d, alt: -10.0d], [depth: 1.0d, heatFactor: 0.5d, hot: false, cloudy: false])
    List ys = (svg =~ /<rect x='[^']+' y='(-?[\d.]+)' width='[^']+' height='20'/).collect { it[1] as double }.sort()
    assert ys.size() == 8
    assert ys[0] >= 40 - 10                                   // first label not above the box top
    (1..<ys.size()).each { assert ys[it] - ys[it - 1] >= 22 }  // no overlap
}

test("a window missing its wall or shades says so on its card") { app ->
    setup(app, false)
    app.state.windows = ["1", "2"]
    app.settings.w2_floor = "1"
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.any { it.contains("needs a wall") && it.contains("no shades") }
    app.rendered.clear(); app.roomViewPage([floor: "1"])
    assert app.rendered.any { it.contains("Needs a wall") && it.contains("No shades") }
}

test("floors and sizes in use cannot be removed; unused ones can") { app ->
    setup(app, false)
    app.appButtonHandler("btnFloorRemove_1")
    assert app.state.floors.contains("1")
    app.appButtonHandler("btnFloorRemove_2")
    assert app.state.floors == ["1"]
    app.settings.w1_size = "1"
    app.appButtonHandler("btnSizeRemove_1")
    assert app.state.sizes.contains("1")
    app.appButtonHandler("btnSizeRemove_2")
    assert app.state.sizes == ["1"]
}

// ------------------------------------------------------------------------------------
// 0.3: quick setup and combining windows
// ------------------------------------------------------------------------------------

def wizSetup = { app ->
    app.settings.shades = [new FakeShade(id: "31", displayName: "Kitchen West Shade"), new FakeShade(id: "32", displayName: "Bedroom Shear 1 Shade"),
                           new FakeShade(id: "33", displayName: "Bedroom BO 1 Shade"), new FakeShade(id: "34", displayName: "Upstairs West BO1")]
    app.clock = at(2027, 6, 21, 12, 0)
    app.initialize(); app.persist()
}

test("window name is the place: the shade name without Shade, BO, Blackout, Sheer or Shear") { app ->
    assert app.windowNameFromShade("Kitchen West Shade") == "Kitchen West"
    assert app.windowNameFromShade("Upstairs West BO1") == "Upstairs West 1"
    assert app.windowNameFromShade("Master Bedroom BO 1 Shade") == "Master Bedroom 1"
    assert app.windowNameFromShade("Master Bedroom Shear 1 Shade") == "Master Bedroom 1"
    assert app.windowNameFromShade("Master Bathroom Shear Shade") == "Master Bathroom"
    assert app.windowNameFromShade("Master Bedroom Door Shade") == "Master Bedroom Door"
    assert app.windowNameFromShade("Boston Room Shade") == "Boston Room"   // only whole words
    assert app.windowNameFromShade("Shade") == "Shade"
}

test("quick setup steps forward and back, and a fresh visit starts at step 1") { app ->
    wizSetup(app)
    app.setupPage([step: 1, n: 1])
    app.appButtonHandler("btnWizNext"); app.appButtonHandler("btnWizNext")
    app.rendered.clear(); app.setupPage([step: 1, n: 1])        // a redraw keeps the step
    assert app.wizStep() == 3 && app.rendered.any { it == "input:wiz_floor_31" }
    app.appButtonHandler("btnWizBack")
    assert app.wizStep() == 2
    app.setupPage([step: 1, n: 2])                               // new visit
    assert app.wizStep() == 1
    (1..9).each { app.appButtonHandler("btnWizNext") }
    assert app.wizStep() == 4                                    // never past the last step
}

test("quick setup: one window per free shade, on its floor with the floor's size, shade in its guessed role") { app ->
    wizSetup(app)
    app.settings.wiz_floor_34 = "2"
    app.appButtonHandler("btnWizCreate"); app.persist()
    List ws = app.windowsList()
    assert ws.size() == 4
    Map k = ws.find { it.name == "Kitchen West" }
    assert k.floor == "1" && k.size == "1" && k.blackoutId == "31" && !k.sheerId
    Map s = ws.find { it.sheerId == "32" }
    assert s.sheerId == "32" && !s.blackoutId
    Map u = ws.find { it.name == "Upstairs West 1" }
    assert u.floor == "2" && u.size == "2" && u.blackoutId == "34"
    assert !app.settings.containsKey("wiz_floor_34")
    app.appButtonHandler("btnWizCreate"); app.persist()          // nothing left to add
    assert app.windowsList().size() == 4
}

test("quick setup: add a floor, and the walls step lists every window") { app ->
    wizSetup(app)
    app.appButtonHandler("btnWizAddFloor")
    assert app.state.floors == ["1", "2", "3"] && app.settings.f3_name == "Floor 3"
    app.appButtonHandler("btnWizCreate")
    app.state.wizStep = 4
    app.rendered.clear(); app.setupPage([:])
    app.windowsList().each { assert app.rendered.contains("input:w${it.id}_wall".toString()) && app.rendered.contains("input:w${it.id}_size".toString()) }
}

test("combine: the other window's shade fills the empty role and that window goes") { app ->
    wizSetup(app)
    app.appButtonHandler("btnWizCreate"); app.persist()
    String bo = app.windowsList().find { it.blackoutId == "33" }.id
    String sh = app.windowsList().find { it.sheerId == "32" }.id
    List opts = app.combineOptions(bo).collect { (it as Map).keySet().toList()[0] }
    assert opts.contains(sh)
    app.settings["w${bo}_combine".toString()] = sh
    app.windowPage([id: bo, n: 9]); app.persist()
    Map w = app.windowFromSettings(bo)
    assert w.blackoutId == "33" && w.sheerId == "32"
    assert !app.state.windows.contains(sh)
    assert app.combineOptions(bo) == []                           // full now
}

test("combine refuses when the window already has both") { app ->
    wizSetup(app)
    app.appButtonHandler("btnWizCreate"); app.persist()
    String a = app.windowsList().find { it.blackoutId == "31" }.id
    String b = app.windowsList().find { it.sheerId == "32" }.id
    app.settings["w${a}_sheer".toString()] = "99"
    assert app.combineWindows(a, b) != null
    assert app.state.windows.contains(b)
}

test("a shade taken out of Settings: its window goes, or just that shade if the window has another") { app ->
    Map d = setup(app, false)                                  // window 1: blackout 11, sheer 12
    FakeShade solo = new FakeShade(id: "13", displayName: "Bath Shear")
    app.settings.shades = [d.b, d.s, solo]
    app.state.windows = ["1", "2", "3"]
    app.settings.w2_name = "Bath"; app.settings.w2_sheer = "13"; app.settings.w2_floor = "1"
    app.settings.w3_name = "Typed by hand"; app.settings.w3_floor = "1"    // no shades yet: kept
    app.settings.shades = [d.b]                                // owner removes 12 and 13
    app.rendered.clear(); app.setupPage([:]); app.persist()
    assert app.state.windows == ["1", "3"]
    assert app.settings.w1_blackout == "11" && !app.settings.containsKey("w1_sheer")
    assert !app.settings.containsKey("w2_name")
    assert app.state.log.any { it.who == "Bath" && it.msg.contains("no longer chosen") }
}

test("no shades chosen at all removes nothing (a glitch must not wipe the setup)") { app ->
    setup(app, false)
    app.settings.shades = []
    app.pruneRemovedShades()
    assert app.state.windows == ["1"] && app.settings.w1_blackout == "11"
}

test("0.4: lowest blackout position applies only when a sheer is on the same window") { app ->
    Map both = west + [blackoutId: "1", sheerId: "2"]
    Map env = [depth: 1.0d, heatFactor: 0.5d, hot: false, cloudy: false, blackoutFloor: 40]
    Map p = app.planWindow(both, sun45, env)
    assert p.sheer == 0 && p.blackout == 40              // geometry says 0; the floor keeps it 40% open
    assert app.planWindow(west + [blackoutId: "1"], sun45, env).blackout == 0
    assert app.planWindow(both, [az: 270.0d, alt: 80.0d], env + [depth: 2.0d]).blackout == 100   // above the floor: unchanged
}

test("0.4: default allowed depth is 4 ft; an untouched 1 ft from earlier versions becomes 4 once") { app ->
    assert app.homeDepth() == 4.0d
    app.settings.defaultDepth = 1
    app.state.initVersion = "0.3.2"
    app.clock = at(2027, 6, 21, 12, 0)
    app.initialize()
    assert app.settings.defaultDepth == 4
    app.settings.defaultDepth = 1                          // chosen again by the owner: kept
    app.initialize()
    assert app.settings.defaultDepth == 1
}

test("0.4: one button turns automatic on (or off) for every window") { app ->
    setup(app, false)
    app.state.windows = ["1", "2"]
    app.settings.w2_floor = "1"
    app.appButtonHandler("btnAllAuto")
    assert app.settings.w1_auto == true && app.settings.w2_auto == true
    app.appButtonHandler("btnAllPreview")
    assert app.settings.w1_auto == false && app.settings.w2_auto == false
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.contains("input:btnAllAuto")
}

test("a window with no wall is never moved (it must not be treated as facing north)") { app ->
    Map d = setup(app, true)
    d.b.commands.clear(); d.s.commands.clear()
    d.b.pos = 100; d.s.pos = 100; app.state.own = [:]; app.state.seen = [:]
    app.settings.remove("w1_wall"); app.settings.remove("w1_facing")
    app.clock = at(2027, 6, 22, 6, 30)                     // early sun from the north-east
    app.tick()
    assert d.b.commands == [] && d.s.commands == []
}

test("sunset in LA on June 21 is about 8:08 PM") { app ->
    long ss = app.sunsetMs(LAT, LON, at(2027, 6, 21, 9, 0), LA)
    assert Math.abs(ss - at(2027, 6, 21, 20, 8)) <= 5 * 60000L
}

test("open before sunset: scheduled for 10 minutes before today's sunset, or tomorrow's once passed") { app ->
    setup(app, false)
    app.settings.openBeforeSunset = true
    app.clock = at(2027, 6, 21, 12, 0); app.initialize()
    long t = app.scheduled.find { it.handler == "openForEvening" }.at
    assert t == app.sunsetMs(LAT, LON, app.clock, LA) - 10 * 60000L
    app.clock = at(2027, 6, 21, 20, 30); app.initialize()
    assert app.scheduled.find { it.handler == "openForEvening" }.at > at(2027, 6, 22, 19, 0)
    app.settings.openBeforeSunset = false; app.initialize()
    assert !app.scheduled.any { it.handler == "openForEvening" }
}

test("open before sunset opens every automatic shade, leaves preview windows, and the sun loop stays off until morning") { app ->
    Map d = setup(app, true)                                  // 5 PM: lowered by the first tick
    assert d.b.pos < 100 && d.s.pos == 0
    app.settings.openBeforeSunset = true
    app.clock = app.sunsetMs(LAT, LON, app.clock, LA) - 10 * 60000L
    app.openForEvening(); app.persist()
    assert d.b.pos == 100 && d.s.pos == 100
    assert app.state.log.any { it.msg.contains("before sunset") }
    assert app.scheduled.find { it.handler == "openForEvening" }.at > app.clock + 20 * 3600000L
    app.clock = app.clock + 5 * 60000L; app.tick()           // sun still on the glass: no re-lowering
    assert d.b.pos == 100 && d.s.pos == 100
}

test("open before sunset never moves a preview window") { app ->
    Map d = setup(app, false)
    d.b.pos = 30; d.s.pos = 0
    app.settings.openBeforeSunset = true
    app.openForEvening()
    assert d.b.commands == [] && d.s.commands == []
}

test("0.4.1: main page buttons turn open-before-sunset on and off, schedule it, and say when") { app ->
    setup(app, false)
    app.clock = at(2027, 6, 21, 12, 0)
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.contains("input:btnEveningOn") && !app.rendered.contains("input:btnEveningOff")
    app.appButtonHandler("btnEveningOn")
    assert app.settings.openBeforeSunset == true
    assert app.scheduled.find { it.handler == "openForEvening" }.at == app.sunsetMs(LAT, LON, app.clock, LA) - 10 * 60000L
    assert app.state.log.any { it.msg.contains("before sunset") && it.msg.contains("on") }
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.contains("input:btnEveningOff")
    assert app.rendered.any { it.toString().contains("opens before sunset at 7:5") }
    app.appButtonHandler("btnEveningOff")
    assert app.settings.openBeforeSunset == false
    assert !app.scheduled.any { it.handler == "openForEvening" }
}

test("a fresh install opens on quick setup") { app ->
    app.clock = at(2027, 6, 21, 12, 0)
    app.mainPage([:])
    assert app.rendered.contains("page:setupPage")
}

// ------------------------------------------------------------------------------------
// 0.3.1: readable floor drawing, place names
// ------------------------------------------------------------------------------------

Map envClear = [depth: 1.0d, heatFactor: 0.5d, hot: false, cloudy: false]
Map night = [az: 0.0d, alt: -10.0d]

test("side-wall labels show full names, outside the box, without overlapping") { app ->
    List ws = (1..6).collect { [name: "Master Bedroom ${it}".toString(), facing: 270.0d, blackoutId: "1", sill: 24.0d, head: 96.0d] }
    String svg = app.floorSvg(ws, night, envClear)
    (1..6).each { assert svg.contains(">Master Bedroom ${it}<") }
    assert !svg.contains("...")
}

test("names are never cut when their box was sized for them (rounding)") { app ->
    List ws = ["Living Room West 1", "Master Bedroom Door", "Kitchen West"].collect { [name: it, facing: 270.0d, blackoutId: "1", sill: 24.0d, head: 96.0d] } +
              ["Kitchen North", "Rec North"].collect { [name: it, facing: 0.0d, blackoutId: "1", sill: 24.0d, head: 96.0d] }
    String svg = app.floorSvg(ws, night, envClear)
    ["Living Room West 1", "Master Bedroom Door", "Kitchen West", "Kitchen North", "Rec North"].each { assert svg.contains(">${it}<") }
    (1..40).each { int n -> String s = "x" * n; assert app.labelText(s) == (n <= 32 ? s : app.labelText(s)) }
}

test("crowded top wall staggers into two rows; only very long names are cut") { app ->
    List ws = (1..5).collect { [name: "Living Room North ${it}".toString(), facing: 0.0d, blackoutId: "1", sill: 24.0d, head: 96.0d] }
    String svg = app.floorSvg(ws, night, envClear)
    List boxes = (svg =~ /<rect x='(-?\d+)' y='(-?\d+)' width='(\d+)' height='20'/).collect { [x: it[1] as int, y: it[2] as int, w: it[3] as int] }
    assert boxes.size() == 5 && boxes.collect { it.y }.unique().size() == 2
    boxes.each { a -> boxes.each { b -> if (!a.is(b) && a.y == b.y) assert a.x + a.w <= b.x || b.x + b.w <= a.x } }
    assert boxes.every { it.x >= 0 }
}

test("0.3.0 auto names become place names; names the owner typed stay") { app ->
    app.settings.shades = [new FakeShade(id: "41", displayName: "Master Bedroom BO 2 Shade"), new FakeShade(id: "42", displayName: "Kitchen North Shade")]
    app.state.windows = ["1", "2"]
    app.state.floors = ["1"]; app.state.sizes = ["1"]; app.state.migrated02 = true
    app.settings.w1_name = "Master Bedroom BO 2"; app.settings.w1_blackout = "41"; app.settings.w1_wall = "0"
    app.settings.w2_name = "Breakfast nook"; app.settings.w2_blackout = "42"; app.settings.w2_wall = "1"
    app.state.initVersion = "0.3.0"
    app.clock = at(2027, 6, 21, 12, 0)
    app.mainPage([:])
    assert app.settings.w1_name == "Master Bedroom 2"
    assert app.settings.w2_name == "Breakfast nook"
}

// ------------------------------------------------------------------------------------
// 0.5: rooms inside floors
// ------------------------------------------------------------------------------------

def roomSetup = { app ->
    app.settings.shades = (1..8).collect { new FakeShade(id: "${60 + it}".toString(), displayName: "S${it}".toString()) }
    app.state.windows = ["1", "2", "3", "4", "5", "6", "7"]
    [["1", "Den North", "1", "1"], ["2", "Den West", "1", "0"], ["3", "Lounge West 1", "1", "0"], ["4", "Lounge West 2", "1", "0"],
     ["5", "Galley West", "1", "0"], ["6", "Main Bedroom 1", "2", "0"], ["7", "Main Bedroom 2", "2", "0"]].eachWithIndex { List w, int i ->
        app.settings["w${w[0]}_name"] = w[1]; app.settings["w${w[0]}_floor"] = w[2]; app.settings["w${w[0]}_wall"] = w[3]
        app.settings["w${w[0]}_sheer"] = "${61 + i}".toString()
    }
    app.state.migrated02 = true; app.state.renamed031 = true
    app.state.initVersion = "0.4.1"
    app.clock = at(2027, 6, 21, 12, 0)
    app.mainPage([:]); app.persist()
}

test("0.5: room guessed from a window name: drop trailing directions, numbers and the word window") { app ->
    assert app.roomNameFromWindow("Rec North") == "Rec"
    assert app.roomNameFromWindow("Living Room West 1") == "Living Room"
    assert app.roomNameFromWindow("Master Bedroom 3") == "Master Bedroom"
    assert app.roomNameFromWindow("Kitchen NW") == "Kitchen"
    assert app.roomNameFromWindow("West window") == null
    assert app.roomNameFromWindow("Window 4") == null
    assert app.roomNameFromWindow("Study") == "Study"
}

test("0.5: upgrading groups windows into rooms by name, each room on its windows' floor, once") { app ->
    roomSetup(app)
    List names = app.state.rooms.collect { app.settings["r${it}_name"] }.sort()
    assert names == ["Den", "Galley", "Lounge", "Main Bedroom"]
    Map w3 = app.windowFromSettings("3"), w4 = app.windowFromSettings("4"), w6 = app.windowFromSettings("6")
    assert w3.room && w3.room == w4.room
    assert app.settings["r${w6.room}_floor"] == "2"
    app.settings["r${w3.room}_name"] = "Living Room"
    app.state.initVersion = "0.4.1"; app.mainPage([:])           // a second upgrade makes no new rooms
    assert app.state.rooms.size() == 4
}

test("0.5: a window's floor follows its room") { app ->
    roomSetup(app)
    String r = app.windowFromSettings("3").room
    app.settings["r${r}_floor"] = "2"
    assert app.windowFromSettings("3").floor == "2" && app.windowFromSettings("4").floor == "2"
}

test("0.5: in a room, labels drop the room's name; a bare number reads Window n") { app ->
    assert app.shortLabel("Rec North", "Rec Room") == "North"
    assert app.shortLabel("Living Room West 1", "Living Room") == "West 1"
    assert app.shortLabel("Master Bedroom 3", "Master Bedroom") == "Window 3"
    assert app.shortLabel("Breakfast nook", "Kitchen") == "Breakfast nook"
    assert app.shortLabel("Kitchen", "Kitchen") == "Kitchen"
}

test("0.5: main page has a section per room, with short labels in the drawing and on the cards") { app ->
    roomSetup(app)
    String den = app.windowFromSettings("1").room
    app.settings["r${den}_name"] = "Den Room"
    app.rendered.clear(); app.mainPage([:])
    assert app.rendered.any { it.startsWith("href:<b>Den Room</b>") && it.contains("<b>North</b>") && it.contains("<b>West</b>") }
    assert app.hrefParams["room_view_${den}"] == [room: den]
    app.rendered.clear(); app.roomViewPage(app.hrefParams["room_view_${den}"])
    assert app.rendered.any { it.startsWith("href:<b>North</b>") }
    String svg = app.rendered.find { it.startsWith("<svg") }
    assert svg && svg.contains(">West<") && !svg.contains("Lounge")
    assert app.hrefParams["win_new_r${den}"]
    String bed = app.windowFromSettings("6").room
    app.rendered.clear(); app.roomViewPage([room: bed])
    assert app.rendered.any { it.startsWith("href:<b>Window 1</b>") }
}

test("0.5: Add a window in a room puts it in that room, on its floor, with the floor's usual size") { app ->
    roomSetup(app)
    String r = app.windowFromSettings("6").room
    app.roomViewPage([room: r])
    app.windowPage(app.hrefParams["win_new_r${r}"]); app.persist()
    String id = app.state.windows[-1]
    assert app.settings["w${id}_room"] == r
    Map w = app.windowFromSettings(id)
    assert w.floor == "2" && app.settings["w${id}_size"] == "2"
}

test("0.5: rooms with windows, and floors with rooms, cannot be removed") { app ->
    roomSetup(app)
    String r = app.windowFromSettings("5").room
    app.appButtonHandler("btnRoomRemove_${r}")
    assert app.state.rooms.contains(r)
    app.removeWindow("5")
    app.appButtonHandler("btnRoomRemove_${r}")
    assert !app.state.rooms.contains(r)
    app.removeWindow("6"); app.removeWindow("7")
    app.appButtonHandler("btnFloorRemove_2")
    assert app.state.floors.contains("2")
}

test("0.5: room page and window page render; the window page offers rooms") { app ->
    roomSetup(app)
    String r = app.windowFromSettings("1").room
    app.settingsPage([:])
    app.roomPage(app.hrefParams["room_${r}"]); app.persist()
    assert app.rendered.contains("input:r${r}_name".toString())
    app.windowPage([id: "1", n: 99])
    assert app.inputs["w1_room"].options.any { (it as Map).containsKey(r) }
    assert !app.rendered.contains("input:w1_floor")
}

test("0.5.1: a shade the app never moved, opened by a person, is left alone for the hold, then protected again") { app ->
    Map d = setup(app, false)
    d.b.pos = 0; d.s.pos = 0
    app.tick(); app.persist()                                  // the app sees both closed
    app.settings.w1_auto = true
    d.s.pos = 100                                              // someone opens the sheer
    app.clock = app.clock + 15 * 60000L; app.tick(); app.persist()
    assert d.s.commands == []
    assert app.state.log.any { it.msg.contains("sheer moved by hand") }
    app.clock = app.clock + 60 * 60000L; app.tick(); app.persist()
    assert d.s.commands == []                                  // still inside the 2 hour hold
    app.clock = app.clock + 61 * 60000L; app.tick(); app.persist()
    assert d.s.commands == [0]                                 // hold over: sun still on the glass
}

test("0.5.1: the first look at a shade, and the app's own moves while they travel, are not hand moves") { app ->
    Map d = setup(app, true)                                   // first tick lowers both
    assert d.s.commands == [0]
    d.s.pos = 60                                               // still travelling down a minute later
    app.clock = app.clock + 60000L; app.tick(); app.persist()
    assert !app.state.log.any { it.msg.contains("by hand") }
    d.s.pos = 0
    app.clock = app.clock + 15 * 60000L; app.tick(); app.persist()
    assert !app.state.log.any { it.msg.contains("by hand") }
}

test("0.6: only moves shades in the chosen modes; logs pausing and resuming once each") { app ->
    Map d = setup(app, false)
    app.settings.activeModes = ["Home"]
    app.settings.w1_auto = true
    app.location.mode = "Away"
    app.tick(); app.tick(); app.persist()
    assert d.b.commands == [] && d.s.commands == []
    assert app.state.log.count { it.msg.contains("Paused") && it.msg.contains("Away") } == 1
    app.location.mode = "Home"
    app.clock = app.clock + 15 * 60000L; app.modeHandler([value: "Home"]); app.persist()
    assert d.s.commands == [0]
    assert app.state.log.any { it.msg.contains("Resumed") }
}

test("0.6: no modes chosen means every mode; a single chosen mode may come as a string") { app ->
    Map d = setup(app, true)
    assert d.s.commands == [0]
    app.settings.activeModes = "Home"
    app.location.mode = "Home"
    assert app.modeAllowed()
    app.location.mode = "Away"
    assert !app.modeAllowed()
}

test("0.6: the evening opening is skipped away from home, and still set for tomorrow") { app ->
    Map d = setup(app, true)
    app.settings.activeModes = ["Home"]
    app.settings.openBeforeSunset = true
    app.location.mode = "Away"
    app.clock = app.sunsetMs(LAT, LON, app.clock, LA) - 10 * 60000L
    d.b.commands.clear(); d.s.commands.clear()
    app.openForEvening(); app.persist()
    assert d.b.commands == [] && d.s.commands == []
    assert app.scheduled.find { it.handler == "openForEvening" }.at > app.clock + 20 * 3600000L
}

test("0.6: a mode change runs the loop at once") { app ->
    setup(app, false)
    assert app.subscriptions.any { it[1] == "mode" && it[2] == "modeHandler" }
}

test("0.6: a position the app last saw hours ago (overnight, or while away) is not a hand move") { app ->
    Map d = setup(app, false)
    app.settings.w1_auto = false
    app.tick(); app.persist()                                  // sees both open at 5 PM
    app.settings.w1_auto = true
    d.s.pos = 0                                                // a night rule closes it
    app.clock = app.clock + 14 * 3600000L                      // next morning
    app.tick(); app.persist()
    assert !app.state.log.any { it.msg.contains("by hand") }
}

test("0.7: overview chips show each shade's live position, the target tick, sun, hold and preview") { app ->
    Map d = setup(app, true)                                   // 5 PM June: sun on the west glass, both lowered
    d.b.pos = 30; d.s.pos = 0
    app.state.hold = ["11": app.clock + 3600000L]
    String chip = app.windowChip(app.windowFromSettings("1"), "West", app.sunNow(), app.envNow())
    assert chip.contains("<b>West</b>") && chip.contains("30/0%")
    assert chip.contains("#f0a020")                            // sun on the glass, and a target tick
    assert chip.contains("held to 6:00 PM")
    assert !chip.contains("preview")
    app.settings.w1_auto = false
    assert app.windowChip(app.windowFromSettings("1"), "West", app.sunNow(), app.envNow()).contains("preview")
}

test("0.7: a shade icon fills the closed part from the top; no target, no tick") { app ->
    String half = app.shadeIcon(50, null, "blackout")
    assert half.contains("height='11' fill='#3b4252'") && !half.contains("<line")
    String open = app.shadeIcon(100, 40, "sheer")
    assert !open.contains("fill='#7f9fc4'") && open.contains("<line")
}

test("0.7: status line says paused, the time, the sun, and the next opening") { app ->
    setup(app, false)
    app.settings.openBeforeSunset = true
    String line = app.statusLine(app.hubLatLon(), app.sunNow())
    assert line.contains("Active") && line.contains("5:00 PM") && line.contains("opens before sunset")
    app.settings.activeModes = ["Home"]; app.location.mode = "Away"
    line = app.statusLine(app.hubLatLon(), app.sunNow())
    assert line.contains("Paused") && !line.contains("opens before sunset")
}

test("0.7.3: a plan row with no sun all day says so in one line") { app ->
    setup(app, false)
    app.settings.w1_wall = "1"                                  // north wall
    app.appButtonHandler("btnPlan_12-21")
    app.rendered.clear(); app.planPage([:])
    String table = app.rendered.find { it.contains("<table") }
    assert table && table.contains("No direct sun today")
    app.settings.w1_wall = "0"                                  // west: sun in the afternoon
    app.rendered.clear(); app.planPage([:])
    assert !app.rendered.find { it.contains("<table") }.contains("No direct sun today")
}


test("pages read in the hub's dark theme: no opaque light backgrounds, no dark red text") { app ->
    // The dark theme draws text white, so a pale background made it unreadable, and #b00 text is
    // too dark on the dark page (seen in Battery Monitor, 2026-12-14). Use rgba tints and #e53935.
    String src = new File(args[0]).getText("UTF-8")
    assert !(src =~ /background(-color)?:\s*#/)
    ["#fde8e8", "#e3f5e3", "#d9f2d9", "#c8c8c8", "color:#b00", "solid #b00"].each { assert !src.contains(it) }
}

test("0.7.5: a shade stuck saying opening is asked for its real position, then protected without a hold") { app ->
    Map d = setup(app, true)                                   // 5 PM June: both lowered and owned
    d.s.commands.clear(); d.b.commands.clear()
    app.state.own = [:]; app.state.seen = [:]
    d.s.pos = 0; d.s.ws = "opening"                            // a rule opened it, but the report never came back
    d.s.onRefresh = { sh -> sh.pos = 100; sh.ws = "open" }
    app.clock = app.clock + 60000L; app.tick(); app.persist()
    assert d.s.refreshes == 0 && d.s.commands == []            // could still be moving
    app.clock = app.clock + 15 * 60000L; app.tick(); app.persist()
    assert d.s.refreshes == 1 && d.s.commands == []
    assert app.state.log.any { it.msg.contains("still says opening") }
    assert app.scheduled.any { it.handler == "tick" && it.at != null }   // looks again soon, not in 15 minutes
    app.clock = app.clock + 60000L; app.tick(); app.persist()
    assert d.s.commands == [0]                                 // lowered to the plan
    assert !app.state.log.any { it.msg.contains("sheer moved by hand") }
}

test("0.7.5: a shade that finishes moving between looks is never refreshed") { app ->
    Map d = setup(app, true)
    d.s.ws = "closing"
    app.clock = app.clock + 60000L; app.tick(); app.persist()
    d.s.ws = "closed"
    app.clock = app.clock + 15 * 60000L; app.tick(); app.persist()
    d.s.ws = "closing"                                         // a new, separate move
    app.clock = app.clock + 15 * 60000L; app.tick(); app.persist()
    assert d.s.refreshes == 0
}

failures.each { println it }
println "${passed} passed, ${failures.size()} failed"
if (failures) System.exit(1)
