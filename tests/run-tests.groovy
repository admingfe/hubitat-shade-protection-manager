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
    Map location = [timeZone: TimeZone.getTimeZone("America/Los_Angeles"), latitude: 34.0522, longitude: -118.2437]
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
    def runEvery15Minutes(String h) { scheduled << [every15: h] }
    def schedule(String cron, String h) { scheduled << [cron: cron, handler: h] }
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
    def currentValue(String attr) { attr == "position" ? pos : null }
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
    app.settings.w1_facing = "90"    // east window: morning sun, behind the wall after midday
    d.b.pos = 100; d.s.pos = 100; app.state.own = [:]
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
    ["mainPage", "planPage", "logPage", "settingsPage"].each { app."$it"([:]) }
    app.windowPage(app.hrefParams["win_1"])
    assert app.rendered.contains("input:w1_facing")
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
    app.mainPage([:])
    Map p = app.hrefParams["win_new"]
    app.windowPage(p); app.persist()
    app.windowPage(p); app.persist()
    assert app.state.windows == ["1", "2"]
}

test("plan page shows a table for the chosen date") { app ->
    setup(app, false)
    app.appButtonHandler("btnPlan_06-21")
    app.rendered.clear(); app.planPage([:])
    String table = app.rendered.find { it.startsWith("<table") }
    assert table && table.contains("West window") && table.contains("B ")
}

test("remove a window clears its settings") { app ->
    setup(app, false)
    app.appButtonHandler("btnRemove_1")
    assert app.state.windows == []
    assert !app.settings.containsKey("w1_facing")
}

// ------------------------------------------------------------------------------------

failures.each { println it }
println "${passed} passed, ${failures.size()} failed"
if (failures) System.exit(1)
