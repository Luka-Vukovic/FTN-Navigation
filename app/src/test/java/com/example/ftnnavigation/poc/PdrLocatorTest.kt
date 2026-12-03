package com.example.ftnnavigation.poc

import androidx.compose.ui.geometry.Offset
import com.example.ftnnavigation.campus.CAMPUS_ID
import com.example.ftnnavigation.campus.CampusData
import com.example.ftnnavigation.campus.GpsFix
import com.example.ftnnavigation.campus.contains
import com.example.ftnnavigation.campus.distanceToWallM
import com.example.ftnnavigation.campus.maxDepthM
import com.example.ftnnavigation.campus.seedGraph
import com.example.ftnnavigation.graph.BuildingGraph
import com.example.ftnnavigation.graph.EdgeType
import com.example.ftnnavigation.graph.INDOOR_BUILDINGS
import com.example.ftnnavigation.graph.IndoorPlan
import com.example.ftnnavigation.graph.Node
import com.example.ftnnavigation.graph.NodeType
import com.example.ftnnavigation.graph.PointM
import com.example.ftnnavigation.graph.StairPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.random.Random

/** Pozicija napolju i u zgradama ([PdrLocator]): prelazi, GPS, ispravka smera - nad pravim grafom. */
class PdrLocatorTest {

    private val campus = CampusData.parse(File("src/main/assets/campus.json").readText())
    private val plans = INDOOR_BUILDINGS.map { IndoorPlan.parse(File("src/main/assets/${it.asset}").readText()) }
    private val stairPaths = plans.flatMap { it.stairPaths() }
    private val openAreas = plans.flatMap { it.openAreas() }
    private val spiralPaths = plans.flatMap { it.spiralPaths() }
    private val graph = seedGraph(campus, plans)
        .let { (nodes, edges) -> BuildingGraph(nodes, edges, campus.placements()) }

    private val declination = 5.5f
    private val stepM = 0.8f

    private fun node(id: String): Node = graph.node(id)!!

    /** Jedini sused čvora na istom spratu iste zgrade (čvorovi ulaza/prolaza su kraj hodnika). */
    private fun inner(id: String): Node =
        graph.neighbors(id).map { it.first }.single { it.buildingId == node(id).buildingId && it.floor == node(id).floor }

    private fun placeOf(node: Node) = if (node.buildingId == CAMPUS_ID) PdrPlace.CAMPUS else PdrPlace(node.buildingId, node.floor)

    /** Locator sa pozicijom na čvoru. */
    /** Lokator sa tačkom na čvoru [id], kao posle starta (ne "Ovde sam" - posle njega GPS izlazak čeka hod). */
    private fun locatorAt(id: String, paths: List<StairPath> = stairPaths) = PdrLocator(graph, campus, declination, paths, openAreas, spiralPaths).apply {
        setPosition(placeOf(node(id)), Offset(node(id).x, node(id).y), measure = false)
    }

    /** Staza daleko od svih zgrada (napolju sigurno). */
    private val outdoor = campus.nodes.filter { it.type == NodeType.STAZA }
        .map { PointM(it.x.toDouble(), it.y.toDouble()) }
        .first { p -> campus.buildings.all { !it.contains(p) && it.distanceToWallM(p) > 30 } }

    private fun campusOffset(p: PointM) = Offset((p.x / campus.widthM).toFloat(), (p.y / campus.heightM).toFloat())

    /** Pozicija (na grafu ako postoji) u metrima kampusa. */
    private fun PdrLocator.position(): PointM {
        val p = match?.let { Offset(it.shownX, it.shownY) } ?: raw!!
        return graph.placement(place.buildingId).toMeters(p.x, p.y)
    }

    /** Magnetski azimut (kao sa senzora) pravca od [from] ka [to] u metrima kampusa (x istok, y jug). */
    private fun magneticAzimuth(from: PointM, to: PointM): Float =
        Math.toDegrees(atan2(to.x - from.x, from.y - to.y)).toFloat() - declination

    /** Hoda ka čvorovima [ids] redom (dok ne stigne na pola koraka), pa još [beyondSteps] koraka istim pravcem. */
    private fun PdrLocator.walk(vararg ids: String, beyondSteps: Int = 0): List<PlaceReason> {
        val reasons = mutableListOf<PlaceReason>()
        var azimuth = 0f
        for (id in ids) {
            val target = graph.position(node(id))
            var steps = 0
            while (hypot(target.x - position().x, target.y - position().y) > stepM / 2) {
                azimuth = magneticAzimuth(position(), target)
                step(azimuth, stepM)?.let(reasons::add)
                check(++steps < 100) { "nije stigao do $id (na $place)" }
            }
        }
        repeat(beyondSteps) { step(azimuth, stepM)?.let(reasons::add) }
        return reasons
    }

    private fun distance(a: PointM, b: PointM) = hypot(a.x - b.x, a.y - b.y)

    @Test
    fun fromCampus_throughEntrance_intoBuilding() {
        val entrance = graph.position(node("K-U-NB-1"))
        val inside = campus.building("NB")!!.labelAt!!.let { (x, y) -> PointM(x.toDouble(), y.toDouble()) }
        // 6 m ispred ulaza, pa pravo ka sredini zgrade.
        val len = distance(entrance, inside)
        val start = PointM(entrance.x - (inside.x - entrance.x) / len * 6, entrance.y - (inside.y - entrance.y) / len * 6)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val reasons = mutableListOf<PlaceReason>()
        repeat(12) { locator.step(magneticAzimuth(start, inside), stepM)?.let(reasons::add) }
        assertEquals(listOf(PlaceReason.ULAZ), reasons)
        assertEquals(PdrPlace("NB", 0), locator.place)
        assertNotNull(locator.match)
    }

    /** Teren 28.10.2026 popodne: napolju naučeno 0,87 m, a u zgradi je hod sporiji - tamo najviše 0,82 m. */
    @Test
    fun stepLength_learnedOutdoors_cappedIndoors() {
        val outside = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
            .apply { setPosition(PdrPlace.CAMPUS, campusOffset(graph.position(node("K-U-NB-1")))) }
        assertEquals(0.87f, outside.baseStepM(0.87f))
        val inside = locatorAt("NB-0-ULAZ")
        assertEquals(0.82f, inside.baseStepM(0.87f))
        assertEquals(0.76f, inside.baseStepM(0.76f))
        // Dugi hodnici (teren 24.11.2026: hodnik AMF-a 40 m, put 119 %).
        assertEquals(0.79f, locatorAt("AMF-0-H250_-10").baseStepM(0.87f))
        assertEquals(0.75f, locatorAt("NTP-1-M1470").baseStepM(0.87f))
        assertEquals(0.75f, locatorAt("F-0-H175_96").baseStepM(0.87f))
    }

    /** Pravac (jedinični) spoljnog zida zgrade [id] najbližeg tački [p]. */
    private fun wallDirection(id: String, p: PointM): PointM {
        val ring = campus.building(id)!!.outline.map { (x, y) -> PointM(x.toDouble(), y.toDouble()) }
        val (a, b) = ring.indices.map { ring[it] to ring[(it + 1) % ring.size] }.minBy { (a, b) -> distanceToSegment(p, a, b) }
        val len = distance(a, b)
        return PointM((b.x - a.x) / len, (b.y - a.y) / len)
    }

    /**
     * Teren 08.10.2026: ulazak u NB "možda 7 koraka pre" - tačka (GPS + PDR) je već bila u obrisu, 5,3 m od ulaza (bočno, a
     * korisnik je išao ka vratima). Ulazak tek kad koraci pređu taj put: tačka 2,5 m u obrisu, ~5,5 m uz zid od ulaza.
     */
    @Test
    fun fromCampus_alreadyInOutlineBeforeDoor_entersAfterWalkingToDoor() {
        val entrance = graph.position(node("K-U-NB-1"))
        val outline = campus.building("NB")!!
        val wall = wallDirection("NB", entrance)
        fun at(along: Double, inward: Double, sign: Double) = PointM(
            entrance.x + wall.x * along - sign * wall.y * inward,
            entrance.y + wall.y * along + sign * wall.x * inward,
        )
        val sign = listOf(1.0, -1.0).single { outline.contains(at(0.0, 2.5, it)) }
        val start = listOf(5.5, -5.5).map { at(it, 2.5, sign) }.first { outline.contains(it) && outline.distanceToWallM(it) >= 1.5 }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val toward = magneticAzimuth(start, at(0.0, 2.5, sign))
        val entered = (1..10).firstOrNull { locator.step(toward, stepM) == PlaceReason.ULAZ }
        assertNotNull(entered)
        // ~6 m do ulaza: najmanje (5,5 − 1) / 0,8 koraka; ranije ulazak odmah, čim je tačka do 6 m od ulaza.
        assertTrue("ušao posle $entered koraka", entered!! >= 5)
        assertEquals(PdrPlace("NB", 0), locator.place)
    }

    /**
     * Teren 22.10.2026, glavni ulaz NTP-a: tačka (GPS + PDR) ~2,5 m u obrisu, ~4 m uz zid od vrata; korisnik ide uz zid i ka
     * spolja, a u zgradu ulazi tek okretom ka hodniku. Ulazak je čekao samo put do vrata - tačka je "ušla" ~10 koraka ranije.
     */
    @Test
    fun fromCampus_inOutlineWalkingOutwardPastDoor_entersOnlyWhenTurningIn() {
        val entrance = graph.position(node("K-U-NTP-3"))
        val inward = inwardOf("NTP-0-ULAZ")
        val wall = PointM(-inward.y, inward.x)
        val outline = campus.building("NTP")!!
        val start = listOf(4.0, -4.0).map { PointM(entrance.x + inward.x * 2.5 + wall.x * it, entrance.y + inward.y * 2.5 + wall.y * it) }
            .first { outline.contains(it) && outline.distanceToWallM(it) >= 1.5 }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        // Ka vratima uz zid (i malo ka spolja) - put do vrata pređen, ali korak ide ka spolja.
        val alongOut = magneticAzimuth(start, PointM(entrance.x - inward.x * 1.5, entrance.y - inward.y * 1.5))
        val early = (1..7).mapNotNull { locator.step(alongOut, stepM) }
        assertTrue("$early", PlaceReason.ULAZ !in early)
        assertEquals(PdrPlace.CAMPUS, locator.place)
        val turnIn = magneticAzimuth(entrance, PointM(entrance.x + inward.x, entrance.y + inward.y))
        val entered = (1..3).firstOrNull { locator.step(turnIn, stepM) == PlaceReason.ULAZ }
        assertNotNull("nije ušao okretom ka hodniku", entered)
        assertEquals(PdrPlace("NTP", 0), locator.place)
    }

    /** Jedinični pravac od ulaza [insideId] (čvor zgrade) ka hodniku, u metrima kampusa. */
    private fun inwardOf(insideId: String): PointM {
        val from = graph.position(node(insideId))
        val to = graph.position(inner(insideId))
        val len = distance(from, to)
        return PointM((to.x - from.x) / len, (to.y - from.y) / len)
    }

    /**
     * Teren 09.10.2026, NB: koraci kroz glavni ulaz ka unutra, a GPS (5-8 m) vuče tačku uz zid, van obrisa - tačka je ostala
     * napolju do "Ovde sam". Ulazak po pravcu koraka kroz vrata.
     */
    @Test
    fun fromCampus_stepsThroughDoor_gpsDraggingAlongWall_enters() {
        val entrance = graph.position(node("K-U-NB-1"))
        val inward = inwardOf("NB-0-ULAZ")
        val wall = wallDirection("NB", entrance)
        val start = PointM(entrance.x - inward.x * 2.5, entrance.y - inward.y * 2.5)
        val gps = PointM(entrance.x - inward.x * 3 + wall.x * 8, entrance.y - inward.y * 3 + wall.y * 8)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val azimuth = magneticAzimuth(entrance, PointM(entrance.x + inward.x, entrance.y + inward.y))
        val entered = (1..8).firstOrNull {
            locator.onGps(GpsFix(gps, 5f), tracking = true)
            locator.step(azimuth, stepM) == PlaceReason.ULAZ
        }
        assertNotNull("nije ušao (tačka ${locator.position()})", entered)
        assertEquals(PdrPlace("NB", 0), locator.place)
    }

    /**
     * Teren 29.10.2026, NB (zadatak do 204): korisnik "pravo prema ulazu", koraci kroz glavni ulaz, a GPS tačnosti ~3 m uz fasadu
     * vuče tačku 7 m u stranu (dalje od vrata nego što traži ulazak po pravcu koraka) - trag samo po koracima prolazi kroz vrata.
     */
    @Test
    fun fromCampus_gpsDragsFarAlongWall_stepTrailThroughDoor_enters() {
        val entrance = graph.position(node("K-U-NB-1"))
        val inward = inwardOf("NB-0-ULAZ")
        val wall = wallDirection("NB", entrance)
        val start = PointM(entrance.x - inward.x * 12, entrance.y - inward.y * 12)
        val gps = PointM(entrance.x - inward.x * 2 + wall.x * 7, entrance.y - inward.y * 2 + wall.y * 7)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val azimuth = magneticAzimuth(entrance, PointM(entrance.x + inward.x, entrance.y + inward.y))
        val entered = (1..24).firstOrNull {
            if (it > 5) locator.onGps(GpsFix(gps, 3f), tracking = true)
            locator.step(azimuth, stepM) == PlaceReason.ULAZ
        }
        assertNotNull("nije ušao (tačka ${locator.position()})", entered)
        assertEquals(PdrPlace("NB", 0), locator.place)
    }

    /**
     * Teren 17.10.2026, AMF: "Ovde sam" ~5 m ispred glavnog ulaza, pa pravo kroz vrata - tačka je ušla metar pred vratima
     * (korisnik: "skoro 10 koraka prerano"). Ulazak po pravcu koraka sada čeka ceo put do vrata.
     */
    @Test
    fun fromCampus_stepsTowardDoor_entersOnlyAtDoor() {
        val entrance = graph.position(node("K-U-AMF-1"))
        val inward = inwardOf("AMF-m1-ULAZ")
        val start = PointM(entrance.x - inward.x * 5, entrance.y - inward.y * 5)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val azimuth = magneticAzimuth(entrance, PointM(entrance.x + inward.x, entrance.y + inward.y))
        val entered = (1..10).firstOrNull { locator.step(azimuth, stepM) == PlaceReason.ULAZ }
        assertNotNull("nije ušao (tačka ${locator.position()})", entered)
        assertTrue("ušao posle $entered koraka, pre vrata", entered!! * stepM >= 5f)
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /** Hod spolja uz zid pored ulaza (pravac koraka nije kroz vrata) nije ulazak. */
    @Test
    fun fromCampus_walkingAlongWallPastDoor_doesNotEnter() {
        val entrance = graph.position(node("K-U-NB-1"))
        val inward = inwardOf("NB-0-ULAZ")
        val wall = wallDirection("NB", entrance)
        val start = PointM(entrance.x - inward.x * 1.5 - wall.x * 8, entrance.y - inward.y * 1.5 - wall.y * 8)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val azimuth = magneticAzimuth(entrance, PointM(entrance.x + wall.x, entrance.y + wall.y))
        val reasons = (1..20).mapNotNull { locator.step(azimuth, stepM) }
        assertTrue("$reasons", reasons.isEmpty())
        assertEquals(PdrPlace.CAMPUS, locator.place)
    }

    /**
     * Teren 09.10.2026 uveče, NTP: korisnik ide pravo ka PASAŽ-u i ~2 koraka od zida skreće uz zid ka glavnom ulazu - ulazak
     * kroz PASAŽ je okinuo, a tačka je stajala na ulazu dok je on hodao uz zid (kasnije lažan izlazak na drugom kraju PASAŽ-a).
     * Sada se ulazak vraća napolje čim pomeraj koraka ide uz zid, a tačka na grafu ne odmiče.
     */
    @Test
    fun enteredThenWalkingAlongWall_backOutside() {
        val entrance = graph.position(node("K-U-NTP-1"))
        val inward = inwardOf("NTP-0-ULAZ-PASAZ-I")
        val main = graph.position(node("K-U-NTP-3"))
        val wall = wallDirection("NTP", entrance).let { w -> if (w.x * (main.x - entrance.x) + w.y * (main.y - entrance.y) > 0) w else PointM(-w.x, -w.y) }
        val start = PointM(entrance.x - inward.x * 6, entrance.y - inward.y * 6)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val towardDoor = magneticAzimuth(start, entrance)
        val entered = (1..12).firstOrNull { locator.step(towardDoor, stepM) == PlaceReason.ULAZ }
        assertNotNull("nije ušao", entered)
        assertEquals(PdrPlace("NTP", 0), locator.place)
        val alongWall = magneticAzimuth(entrance, PointM(entrance.x + wall.x, entrance.y + wall.y))
        val back = (1..10).firstOrNull { locator.step(alongWall, stepM) == PlaceReason.NIJE_USAO }
        assertNotNull("ostao u zgradi", back)
        assertEquals(PdrPlace.CAMPUS, locator.place)
        // Ne ulazi odmah opet kroz isti ulaz.
        val again = (1..4).mapNotNull { locator.step(alongWall, stepM) }
        assertTrue("$again", again.isEmpty())
    }

    /**
     * Teren 30.11.2026, MI (glavni ulaz, LG 002 -> MI D5): ulazak je okinuo na vratima, a prvi metri u predvorju su išli ~70° pored -
     * ulazak je vraćen napolje, pa je tačka 65 s išla "napolju" kroz zgradu, 6-10 m u obrisu (MI nigde nije 15 m od zida). Posle
     * vraćenog ulaska u istu zgradu važi niži prag dubine: tačka duboko u obrisu MI -> opet u MI.
     */
    @Test
    fun rejectedEntry_thenDeepInsideNarrowBuilding_entersAgain() {
        val entrance = graph.position(node("K-U-MI-1"))
        val inward = inwardOf("MI-0-ULAZ")
        val start = PointM(entrance.x - inward.x * 6, entrance.y - inward.y * 6)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val towardDoor = magneticAzimuth(start, entrance)
        assertNotNull("nije ušao", (1..12).firstOrNull { locator.step(towardDoor, stepM) == PlaceReason.ULAZ })
        assertEquals(PdrPlace("MI", 0), locator.place)
        val skewed = towardDoor + 70f
        assertNotNull("ulazak nije vraćen", (1..10).firstOrNull { locator.step(skewed, stepM) == PlaceReason.NIJE_USAO })
        assertEquals(PdrPlace.CAMPUS, locator.place)
        val outline = campus.building("MI")!!
        assertTrue("MI je uži od 2 x 15 m", outline.maxDepthM() < 15.0)
        // Dalje u zgradu, pravcem predvorja.
        val again = (1..30).firstNotNullOfOrNull { locator.step(towardDoor, stepM) }
        assertEquals(PlaceReason.ULAZ, again)
        assertEquals(PdrPlace("MI", 0), locator.place)
    }

    /**
     * Teren 01.12.2026 (MI, glavni ulaz, ITCS-RC -> MI A2-1): ulazak po GPS-u kroz vrata, pa koraci u predvorju ~60° levo od stvarnog
     * pravca (kompas kod tih vrata; 30.11. ~70° desno) - posle 4 m ulazak je vraćen ("uz zid"), a GPS je tada bio 8 m iza vrata.
     * Dok tačna lokacija ide kroz ta vrata dublje u zgradu, ulazak ostaje.
     */
    @Test
    fun enteredThenSkewedSteps_gpsGoingIn_staysInside() {
        val entrance = graph.position(node("K-U-MI-1"))
        val inward = inwardOf("MI-0-ULAZ")
        val start = PointM(entrance.x - inward.x * 6, entrance.y - inward.y * 6)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val towardDoor = magneticAzimuth(start, entrance)
        assertNotNull("nije ušao", (1..12).firstOrNull { locator.step(towardDoor, stepM) == PlaceReason.ULAZ })
        val skewed = towardDoor - 60f
        // Od vrata sa plana (ulaz kampusa MI je OSM tačka 3,3 m u stranu).
        val door = graph.position(node("MI-0-ULAZ"))
        val reasons = (1..10).mapNotNull { i ->
            val gps = PointM(door.x + inward.x * (3 + i), door.y + inward.y * (3 + i))
            locator.onGps(GpsFix(gps, 4f, elapsedNs = i * 1_000_000_000L), tracking = true)
            locator.step(skewed, stepM)
        }
        assertTrue("$reasons", PlaceReason.NIJE_USAO !in reasons)
        assertEquals(PdrPlace("MI", 0), locator.place)
    }

    /** Ulazak pa hod hodnikom u zgradu (pravac ulaza) ostaje u zgradi. */
    @Test
    fun enteredThenWalkingIn_staysInside() {
        val entrance = graph.position(node("K-U-NTP-1"))
        val inward = inwardOf("NTP-0-ULAZ-PASAZ-I")
        val start = PointM(entrance.x - inward.x * 6, entrance.y - inward.y * 6)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val azimuth = magneticAzimuth(start, entrance)
        val reasons = (1..25).mapNotNull { locator.step(azimuth, stepM) }
        assertEquals(listOf(PlaceReason.ULAZ), reasons)
        assertEquals(PdrPlace("NTP", 0), locator.place)
    }

    /** Tačka napolju nesumnjivo duboko u obrisu zgrade sa planom (ulaz nije prepoznat) -> na najbliži hodnik prizemlja. */
    @Test
    fun deepInsideOutline_entersNearestCorridor() {
        val outline = campus.building("NTP")!!
        val deep = (0..450 step 2).flatMap { x -> (0..345 step 2).map { y -> PointM(x.toDouble(), y.toDouble()) } }
            .first { outline.contains(it) && outline.distanceToWallM(it) >= 20 }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(deep)) }
        val reasons = (1..6).mapNotNull { locator.step(it * 90f, 0.3f) }
        assertEquals(listOf(PlaceReason.ULAZ), reasons)
        assertEquals(PdrPlace("NTP", 0), locator.place)
        assertNotNull(locator.match)
    }

    /**
     * Teren 27.10.2026, NTP: korisnik spolja uz istočni zid, telefon u džepu (oba senzora smera ćute), GPS 11-12 m u obrisu, a
     * tačka 14-15 m - lažan ulazak kroz PASAŽ. Dok je smer zamrznut, duboko u obrisu mora biti i GPS.
     */
    @Test
    fun headingFrozen_deepInsideOutline_entersOnlyWhenGpsIsDeepToo() {
        val outline = campus.building("NTP")!!
        val grid = (0..450).flatMap { x -> (0..345).map { y -> PointM(x.toDouble(), y.toDouble()) } }.filter { outline.contains(it) }
        val deep = grid.first { outline.distanceToWallM(it) >= 20 }
        val shallow = grid.filter { outline.distanceToWallM(it) in 10.0..12.0 }.minBy { distance(it, deep) }
        val deeper = grid.filter { outline.distanceToWallM(it) >= 18 }.minBy { distance(it, deep) }
        for ((gps, expected) in listOf(shallow to emptyList(), deeper to listOf(PlaceReason.ULAZ))) {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace.CAMPUS, campusOffset(deep))
            }
            locator.headingFrozen = true
            locator.onGps(GpsFix(gps, 7f, elapsedNs = 1_000_000_000L), tracking = true)
            val reasons = (1..6).mapNotNull { locator.step(it * 90f, 0.3f, timeNs = (it + 1) * 600_000_000L) }
            assertEquals("GPS ${"%.1f".format(outline.distanceToWallM(gps))} m u obrisu", expected, reasons)
        }
    }

    /**
     * Teren 09.10.2026, NTP prizemlje: tačka na slepom kraju hodnika, korisnik se ~10 m vrti u holu - izvlačenje zaglavljene
     * tačke ju je stavilo na 15 m udaljen "ULAZ - FTN" i sledeći korak je bio izlazak na kampus.
     */
    @Test
    fun stuckAtCorridorEnd_walkingTowardFarExit_doesNotLeave() {
        val locator = locatorAt("NTP-0-H450")
        // Azimuti koraka sa snimka (hod-20261009-112308, 362-383 s): hodnikom do kraja, pa po holu.
        val azimuths = listOf(
            249, 246, 243, 232, 223, 210, 200, 177, 184, 200, 217, 230, 227, 224, 224, 223, 229, 230, 235, 235, 236, 231,
            228, 228, 222, 220, 220, 214, 210, 201, 191, 183,
        )
        val reasons = azimuths.mapNotNull { locator.step(it.toFloat(), stepM) }
        assertTrue("$reasons", reasons.isEmpty())
        assertEquals(PdrPlace("NTP", 0), locator.place)
    }

    /**
     * Do kraja hodnika [gateId], pa dalje pravcem hodnika dok pozicija ne stigne na [targetId] (kraj hodnika druge
     * zgrade ili ulaz na kampusu; ili na krak odmah posle prolaza - trem Kule na podest S1 AMF-a). Vraća razloge i broj koraka
     * posle kraja hodnika.
     */
    private fun PdrLocator.passThrough(gateId: String, targetId: String): Pair<List<PlaceReason>, Int> {
        val reasons = walk(gateId).toMutableList()
        val azimuth = magneticAzimuth(graph.position(inner(gateId)), graph.position(node(gateId)))
        val target = node(targetId)
        var steps = 0
        while (!(place == placeOf(target) && (onStairs || distance(position(), graph.position(target)) < 0.01))) {
            step(azimuth, stepM)?.let(reasons::add)
            check(++steps < 60) { "nije stigao do $targetId (na $place)" }
        }
        return reasons to steps
    }

    @Test
    fun outOfBuilding_throughEntrance_ontoCampus() {
        val locator = locatorAt(inner("NB-0-ULAZ").id)
        val (reasons, steps) = locator.passThrough("NB-0-ULAZ", "K-U-NB-1")
        assertEquals(listOf(PlaceReason.PROLAZ), reasons)
        assertTrue("koraka $steps", steps <= 3)
        assertEquals(PdrPlace.CAMPUS, locator.place)
        assertNull(locator.match)
    }

    /** Ulaz koji je samo kraj hodnika (bez izlaska) ne prebacuje - korisnik se okrenuo. */
    @Test
    fun atEntrance_turningBack_staysInside() {
        val locator = locatorAt(inner("NB-0-ULAZ").id)
        locator.walk("NB-0-ULAZ")
        val reasons = locator.walk(inner("NB-0-ULAZ").id)
        assertTrue(reasons.isEmpty())
        assertEquals(PdrPlace("NB", 0), locator.place)
    }

    @Test
    fun nbToKula_throughGroundFloorPassage() {
        val locator = locatorAt(inner("NB-0-PROLAZ").id)
        val (reasons, steps) = locator.passThrough("NB-0-PROLAZ", "KULA-0-PROLAZ-NB")
        assertEquals(listOf(PlaceReason.PROLAZ), reasons)
        assertTrue("koraka $steps", steps <= 4)
        // Dalje se hoda po grafu Kule.
        locator.walk(inner("KULA-0-PROLAZ-NB").id)
        assertEquals(PdrPlace("KULA", 0), locator.place)
        assertNotNull(locator.match)
    }

    /**
     * Teren 03.10.2026: na putu ka Kuli tačka je skrenula u granu sale 021 (vrata uz hol) i ostala u sali ~45
     * koraka - prolaz nije okinuo. Iz sale, hodom pravcem hodnika ka prolazu, tačka se vraća u hodnik i prelazi.
     */
    @Test
    fun trappedInRoomBesideCorridor_walkingOn_reachesKula() {
        val locator = locatorAt("NB-0-021-3")
        // Pravac hodnika (vrata 021-3 su od 30.10.2026 pri kraju sobe, pa čvor naspram njih nije više na 537).
        val azimuth = magneticAzimuth(graph.position(node("NB-0-H633_420")), graph.position(inner("NB-0-PROLAZ")))
        val reasons = mutableListOf<PlaceReason>()
        var steps = 0
        while (locator.place != PdrPlace("KULA", 0)) {
            locator.step(azimuth, stepM)?.let(reasons::add)
            check(++steps < 60) { "nije stigao do Kule (na ${locator.place}, ${locator.match?.point})" }
        }
        assertEquals(listOf(PlaceReason.PROLAZ), reasons)
    }

    /** Teren 03.10.2026: u NB prizemlju kompas je vukao ~+22° ka salama uz hodnik - tačka mora ostati u hodniku do Kule. */
    @Test
    fun nbToKula_compassDraggingTowardRooms_staysInCorridor() {
        val locator = locatorAt("NB-0-H633_420")
        val azimuth = magneticAzimuth(graph.position(node("NB-0-H633_420")), graph.position(inner("NB-0-PROLAZ"))) + 22f
        val reasons = mutableListOf<PlaceReason>()
        var steps = 0
        while (locator.place != PdrPlace("KULA", 0)) {
            locator.step(azimuth, stepM)?.let(reasons::add)
            assertTrue("u sali: ${locator.match?.point}", locator.match?.point?.let { it.from.type == NodeType.HODNIK || it.to.type == NodeType.HODNIK } ?: true)
            check(++steps < 60) { "nije stigao do Kule (na ${locator.place}, ${locator.match?.point})" }
        }
        assertEquals(listOf(PlaceReason.PROLAZ), reasons)
    }

    /**
     * Teren 04.10.2026: kompas ~+35° (ka gornjoj strani plana), korisnik ide hodnikom NB prizemlja ka holu - tačka je
     * na raskrsnici skrenula u krak ka prolazu u Amfiteatre (10,8 m naviše), prešla ga i okinula prolaz u AMF.
     */
    @Test
    fun nbCorridor_compassDraggingTowardAmfBranch_noPassageToAmf() {
        val locator = locatorAt("NB-0-H736_420")
        val azimuth = magneticAzimuth(graph.position(node("NB-0-H736_420")), graph.position(inner("NB-0-PROLAZ"))) + 35f
        val reasons = mutableListOf<PlaceReason>()
        var steps = 0
        while (locator.place != PdrPlace("KULA", 0)) {
            locator.step(azimuth, stepM)?.let(reasons::add)
            assertTrue("skrenula u krak ka AMF-u: ${locator.match?.point}", locator.place.buildingId != "AMF")
            check(++steps < 70) { "nije stigao do Kule (na ${locator.place}, ${locator.match?.point})" }
        }
        assertEquals(listOf(PlaceReason.PROLAZ), reasons)
    }

    @Test
    fun nbToKula_throughFirstFloorPassage() {
        val locator = locatorAt(inner("NB-1-PROLAZ").id)
        locator.passThrough("NB-1-PROLAZ", "KULA-1-PROLAZ-NB")
        assertEquals(PdrPlace("KULA", 1), locator.place)
    }

    /** Trem Kula - Amfiteatri vodi na međunivo; bira se nivo najbliži spratu sa koga se dolazi (prizemlje). */
    @Test
    fun kulaToAmf_throughPorch_toNearestLevel() {
        val locator = locatorAt(inner("KULA-0-PROLAZ-AMF").id)
        locator.passThrough("KULA-0-PROLAZ-AMF", "AMF-0-PROLAZ-KULA")
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Isti trem, a odredište je na -1: tamo se i stiže (teren 16.10.2026: dva puta iz trema pravo niz srednji krak na -1, a tačka
     * je otišla u prizemlje; po koracima na podestu se gore i dole ne razlikuju).
     */
    @Test
    fun kulaToAmf_throughPorch_toDestinationLevel() {
        val locator = locatorAt(inner("KULA-0-PROLAZ-AMF").id)
        locator.destination = PdrPlace("AMF", -1)
        locator.passThrough("KULA-0-PROLAZ-AMF", "AMF-m1-PROLAZ-KULA")
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Iz trema na podest S1 pa srednjim krakom u suteren: krak (13 gazišta, u grafu 3,5 m) se hoda kratkim koracima, ne kao
     * hodnik. Teren 03.11.2026 (Kula -> Biblioteka): tačka je krak prešla punim koracima i otišla hodnikom −1 12 m ispred korisnika.
     */
    @Test
    fun kulaToAmf_throughPorch_downMiddleFlightOnTreads() {
        val locator = locatorAt(inner("KULA-0-PROLAZ-AMF").id)
        locator.destination = PdrPlace("AMF", -1)
        locator.passThrough("KULA-0-PROLAZ-AMF", "AMF-m1-PROLAZ-KULA")
        assertEquals(PdrPlace("AMF", -1), locator.place)
        assertTrue("posle trema na kraku", locator.onStairs)
        val down = pathAzimuth("AMF/S1", -1, 1, 0)
        var steps = 0
        while (locator.onStairs) {
            locator.step(down, stepM)
            check(++steps < 30) { "nije sišao sa kraka (na ${locator.place})" }
        }
        assertTrue("koraka na kraku: $steps", steps >= 12)
        assertEquals(PdrPlace("AMF", -1), locator.place)
        assertTrue("posle kraka kod dna S1", distance(locator.position(), graph.position(node("AMF-m1-S1"))) < 2.5)
    }

    /**
     * Teren 03.11.2026 (NTP II): stajao pored S2 i osvrtao se - "koraci" premeštanja u mestu (razmaci 1,7 / 0,30 / 0,34 / 1,6 /
     * 1,4 s) su tačku sa kratke kose ivice odveli na krak naniže ("ipak jeste dok stojim"). Isti put u hodu ulazi na krak.
     */
    @Test
    fun ntpS2_twitchingInPlace_doesNotEnterFlight() {
        fun run(gapsS: List<Double>): PdrLocator {
            val locator = locatorAt("NTP-2-M1608")
            var t = 0L
            val north = magneticAzimuth(graph.position(node("NTP-2-M1608")), graph.position(node("NTP-2-M1470")))
            repeat(4) {
                t += 600_000_000L
                locator.step(north, stepM, timeNs = t)
            }
            val toward = magneticAzimuth(graph.position(node("NTP-2-M1470")), graph.position(node("NTP-2-S2-D")))
            for (gap in gapsS) {
                t += (gap * 1e9).toLong()
                locator.step(toward, stepM, timeNs = t)
                if (locator.onStairs) break
            }
            return locator
        }
        assertFalse("trzaji u mestu", run(listOf(1.71, 0.30, 0.34, 1.58, 1.43)).onStairs)
        assertTrue("hod", run(List(5) { 0.6 }).onStairs)
    }

    @Test
    fun amfToF_throughBridge() {
        val locator = locatorAt(inner("AMF-0-PROLAZ-F").id)
        locator.passThrough("AMF-0-PROLAZ-F", "F-0-PROLAZ-AMF")
        assertEquals(PdrPlace("F", 0), locator.place)
    }

    @Test
    fun nbToAmf_throughGlassPassage() {
        val locator = locatorAt(inner("NB-0-PROLAZ-AMF").id)
        locator.passThrough("NB-0-PROLAZ-AMF", "AMF-0-PROLAZ-NB")
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /** Dug prolaz (Kula - AMF, 17 m) se prelazi koracima: do pola puta tačka je u Kuli, van grafa. */
    @Test
    fun longPassage_takesSteps() {
        val locator = locatorAt(inner("KULA-0-PROLAZ-AMF").id)
        val (_, steps) = locator.passThrough("KULA-0-PROLAZ-AMF", "AMF-0-PROLAZ-KULA")
        assertTrue("koraka $steps", steps in 18..24)
        val again = locatorAt(inner("KULA-0-PROLAZ-AMF").id)
        again.walk("KULA-0-PROLAZ-AMF", beyondSteps = 6)
        assertEquals(PdrPlace("KULA", 0), again.place)
        assertNull(again.match)
        // Ruta kreće od kraja prolaza ka kome ide, ne od kraja hodnika iza korisnika (teren 30.10.2026 popodne: na tremu
        // AMF -> Kula linija rute je vodila nazad na vrh S1).
        assertEquals(listOf("AMF-0-PROLAZ-KULA"), again.routeStarts().map { it.id })
    }

    /** Okret nazad u prolazu vraća na kraj hodnika iz koga se izašlo. */
    @Test
    fun passage_turningBack_returnsToCorridor() {
        val locator = locatorAt(inner("KULA-0-PROLAZ-AMF").id)
        locator.walk("KULA-0-PROLAZ-AMF", beyondSteps = 6)
        locator.walk(inner("KULA-0-PROLAZ-AMF").id)
        assertEquals(PdrPlace("KULA", 0), locator.place)
        assertNotNull(locator.match)
        assertTrue(locator.routeStarts().isEmpty())
    }

    private val east = 90f - declination

    private fun outdoorLocator() =
        PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor)) }

    /** Hoda [steps] koraka sa kompasom zakrenutim za [compassErrorDeg] od pravog istoka, pa označi stvarno mesto. */
    private fun PdrLocator.walkEastAndMark(from: PointM, steps: Int, compassErrorDeg: Float): HeadingCheck? {
        repeat(steps) { step(east + compassErrorDeg, stepM) }
        return setPosition(PdrPlace.CAMPUS, campusOffset(PointM(from.x + steps * stepM, from.y)))
    }

    /**
     * Izbor prostorije pored sebe ([PlaceReason.SALA], `learnHeading` = false): pozicija se postavlja, ali greška smera se ne meri
     * ni uči - korisnik je bio "pored" sale, ne na vratima. Sledeće pravo označavanje meri od tog mesta.
     */
    @Test
    fun roomPick_setsPosition_withoutLearningHeading() {
        val locator = outdoorLocator()
        repeat(20) { locator.step(east + 40f, stepM) }
        val end = PointM(outdoor.x + 20 * stepM, outdoor.y)
        assertNull(locator.setPosition(PdrPlace.CAMPUS, campusOffset(end), learnHeading = false))
        assertNull(locator.headingErrorDeg)
        assertEquals(0f, locator.headingBiasDeg, 0f)
        assertEquals(campusOffset(end), locator.raw)
        val again = locator.walkEastAndMark(end, 20, compassErrorDeg = 40f) as HeadingCheck.Measured
        assertEquals(40f, again.errorDeg, 0.5f)
    }

    /** Kompas zakrenut 40°: označavanje posle 16 m hoda meri grešku i ispravlja smer za dalje korake. */
    @Test
    fun recalibration_correctsHeadingBias() {
        val locator = outdoorLocator()
        val check = locator.walkEastAndMark(outdoor, 20, compassErrorDeg = 40f) as HeadingCheck.Measured
        assertEquals(40f, check.errorDeg, 0.5f)
        assertEquals(40f, check.residualDeg, 0.5f)
        assertEquals(1f, check.lengthRatio, 0.01f)
        assertTrue(check.reliable && check.applied)
        assertEquals(40f, locator.headingErrorDeg!!, 0.5f)
        val end = PointM(outdoor.x + 20 * stepM, outdoor.y)
        locator.step(east + 40f, stepM)
        val moved = locator.position()
        assertEquals(stepM.toDouble(), moved.x - end.x, 0.01)
        assertEquals(0.0, moved.y - end.y, 0.01)
        // Ispravka važi i za smer na ekranu.
        assertEquals(90f, locator.headingOnPlan(east + 40f), 0.01f)
    }

    /** Druga rekalibracija: ukupna greška kompasa i koliko je promašio uz ispravku od prve; ispravka = prosek merenja. */
    @Test
    fun secondRecalibration_reportsTotalAndResidual() {
        val locator = outdoorLocator()
        locator.walkEastAndMark(outdoor, 20, compassErrorDeg = 40f)
        val from = PointM(outdoor.x + 20 * stepM, outdoor.y)
        val check = locator.walkEastAndMark(from, 20, compassErrorDeg = 50f) as HeadingCheck.Measured
        assertEquals(50f, check.errorDeg, 0.5f)
        assertEquals(10f, check.residualDeg, 0.5f)
        assertEquals(45f, locator.headingErrorDeg!!, 0.5f)
        assertEquals(-45f, locator.headingBiasDeg, 0.5f)
    }

    /**
     * Zajednička ispravka (teren 09.10.2026: greška +4..+17° i napolju i u svim zgradama): izmerena napolju važi i u zgradi,
     * ostaje posle Reset-a, i prenosi se ([learnedHeadingErrors] / [PdrLocator.restoreHeadingErrors]); prosek poslednjih 5.
     */
    @Test
    fun sharedCorrection_measuredOutside_appliesInBuilding_keptAfterReset() {
        val locator = outdoorLocator()
        locator.walkEastAndMark(outdoor, 20, compassErrorDeg = 12f)
        locator.setPosition(PdrPlace("NB", 0), Offset(node("NB-0-ULAZ").x, node("NB-0-ULAZ").y))
        assertEquals(-12f, locator.headingBiasDeg, 0.5f)
        locator.reset()
        assertEquals(12f, locator.headingErrorDeg!!, 0.5f)
        val other = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { restoreHeadingErrors(locator.learnedHeadingErrors) }
        assertEquals(-12f, other.headingBiasDeg, 0.5f)
        other.restoreHeadingErrors(listOf(1f, 2f, 3f, 4f, 5f, 6f, 7f))
        assertEquals(5f, other.headingErrorDeg!!, 1e-4f)
    }

    /** Isključena ispravka: označavanje samo meri (celu grešku); uključivanje primenjuje izmereno. */
    @Test
    fun correctionOff_onlyMeasures() {
        val locator = outdoorLocator().apply { applyCorrection = false }
        locator.walkEastAndMark(outdoor, 20, compassErrorDeg = 40f).let { it as HeadingCheck.Measured }.let {
            assertEquals(40f, it.errorDeg, 0.5f)
            assertTrue(it.reliable && !it.applied)
        }
        assertEquals(0f, locator.headingBiasDeg, 0f)
        assertEquals(40f, locator.headingErrorDeg!!, 0.5f)
        assertEquals(130f, locator.headingOnPlan(east + 40f), 0.01f)
        // I drugo merenje bez ispravke daje celu grešku (ne ostatak).
        val from = PointM(outdoor.x + 20 * stepM, outdoor.y)
        val again = locator.walkEastAndMark(from, 20, compassErrorDeg = 40f) as HeadingCheck.Measured
        assertEquals(40f, again.errorDeg, 0.5f)
        assertEquals(40f, again.residualDeg, 0.5f)
        locator.applyCorrection = true
        assertEquals(90f, locator.headingOnPlan(east + 40f), 0.01f)
    }

    /**
     * Ispravka iz pravca hodnika (12.10.2026): hod hodnikom NB prizemlja (istočni deo - duge ivice; zapadni deo je podeljen
     * na ivice kraće od 3 m i tu se ne uči) sa kompasom +10° - ispravka ide ka −10°; posle 20 min bez učenja se zaboravlja
     * (09.10.2026: jutarnja iz NTP-a je uveče u NB-u bila pogrešna). Isključena ispravka ne uči.
     */
    @Test
    fun corridorWalk_learnsCompassError_forgottenAfterTwentyMinutes() {
        val azimuth = magneticAzimuth(graph.position(node("NB-0-H736_420")), graph.position(node("NB-0-H1021_420"))) + 10f
        val off = locatorAt("NB-0-H736_420").apply { applyCorrection = false }
        repeat(30) { off.step(azimuth, stepM, timeNs = it * 600_000_000L) }
        assertEquals(0f, off.corridorBiasDeg, 0f)

        val locator = locatorAt("NB-0-H736_420")
        repeat(30) { locator.step(azimuth, stepM, timeNs = it * 600_000_000L) }
        assertEquals(PdrPlace("NB", 0), locator.place)
        assertTrue("naučeno ${locator.corridorBiasDeg}", locator.corridorBiasDeg in -10f..-2f)
        assertEquals(locator.corridorBiasDeg, locator.headingBiasDeg, 1e-6f)
        val learned = locator.corridorBiasDeg
        locator.step(azimuth, stepM, timeNs = 30 * 600_000_000L + 10 * 60_000_000_000L)
        assertTrue("posle 10 min još važi", locator.corridorBiasDeg <= learned)
        locator.step(azimuth, stepM, timeNs = 31 * 600_000_000L + 31 * 60_000_000_000L)
        // Isti korak posle brisanja već ponovo uči (deo stepena).
        assertEquals(0f, locator.corridorBiasDeg, 0.5f)
    }

    /** Pokazivač dok se hoda hodnikom: pravac hodnika u smeru hoda, i kad kompas vuče u stranu (teren 17.10.2026). */
    @Test
    fun corridorPointer_alongCorridorInWalkingDirection() {
        val from = graph.position(node("NB-0-H736_420"))
        val to = graph.position(node("NB-0-H1021_420"))
        val azimuth = magneticAzimuth(from, to)
        val locator = locatorAt("NB-0-H736_420").apply { applyCorrection = false }
        repeat(6) { locator.step(azimuth + 15f, stepM) }
        val axis = locator.headingOnPlan(azimuth)
        // Smer koraka je 15° pored, pokazivač ide hodnikom; nazad - suprotan smer hodnika.
        assertEquals(0f, angleDiffDeg(locator.corridorHeadingOnPlan(locator.headingOnPlan(azimuth + 15f))!!, axis), 0.5f)
        assertEquals(0f, angleDiffDeg(locator.corridorHeadingOnPlan(locator.headingOnPlan(azimuth + 190f))!!, axis + 180f), 0.5f)
        // Popreko na hodnik (npr. okrenut ka vratima) - smer telefona.
        assertNull(locator.corridorHeadingOnPlan(locator.headingOnPlan(azimuth + 80f)))
    }

    /** Ispravka uključena/isključena usred puta: PDR put je mešavina dva smera - ne meri se. */
    @Test
    fun correctionToggledWhileWalking_notMeasured() {
        val locator = outdoorLocator()
        locator.walkEastAndMark(outdoor, 20, compassErrorDeg = 40f)
        val from = PointM(outdoor.x + 20 * stepM, outdoor.y)
        repeat(10) { locator.step(east + 40f, stepM) }
        locator.applyCorrection = false
        val check = locator.walkEastAndMark(PointM(from.x + 10 * stepM, from.y), 10, compassErrorDeg = 40f)
        assertEquals(HeadingCheck.Interrupted, check)
        assertEquals(40f, locator.headingErrorDeg!!, 0.5f)
        // Posle novog sidra se opet meri.
        val next = PointM(from.x + 20 * stepM, from.y)
        assertTrue(locator.walkEastAndMark(next, 20, compassErrorDeg = 40f) is HeadingCheck.Measured)
    }

    @Test
    fun recalibration_afterShortWalk_keepsHeading() {
        val locator = outdoorLocator()
        val check = locator.walkEastAndMark(outdoor, 8, compassErrorDeg = 40f)
        assertEquals(8 * stepM, (check as HeadingCheck.TooShort).actualM, 0.01f)
        assertEquals(0f, locator.headingBiasDeg, 0f)
        assertNull(locator.headingErrorDeg)
    }

    /** PDR put 16 m, a označeno 40 m dalje: zbrkan put ili pogrešan dodir - meri se, ali se ne uči. */
    @Test
    fun recalibration_lengthMismatch_unreliable() {
        val locator = outdoorLocator()
        repeat(20) { locator.step(east + 20f, stepM) }
        val check = locator.setPosition(PdrPlace.CAMPUS, campusOffset(PointM(outdoor.x + 40, outdoor.y))) as HeadingCheck.Measured
        assertEquals(0.4f, check.lengthRatio, 0.01f)
        assertTrue(!check.reliable)
        assertEquals(0f, locator.headingBiasDeg, 0f)
        assertNull(locator.headingErrorDeg)
    }

    /**
     * Teren 20.10.2026 (NTP III): hod tamo-nazad, pa "Ovde sam" - zbir koraka kao vektor je mali deo pređenog puta, ugao između
     * njega i stvarnog puta nije greška smera ("+50°" je bila naučena). Meri se, ali se ne uči.
     */
    @Test
    fun recalibration_afterWalkingThereAndBack_unreliable() {
        val locator = outdoorLocator()
        repeat(40) { locator.step(east, stepM) }
        repeat(25) { locator.step(east + 180f, stepM) }
        val check = locator.setPosition(PdrPlace.CAMPUS, campusOffset(PointM(outdoor.x + 6, outdoor.y + 10))) as HeadingCheck.Measured
        assertTrue(check.lengthRatio in 0.5f..2f)
        assertTrue(!check.reliable)
        assertNull(locator.headingErrorDeg)
    }

    /** Označavanje na drugom spratu (stepenice) nije poređenje puta - smer se ne dira. */
    @Test
    fun recalibration_onOtherFloor_keepsHeading() {
        val locator = locatorAt(inner("NB-0-ULAZ").id)
        repeat(20) { locator.step(0f, stepM) }
        val up = node("NB-1-PROLAZ")
        assertNull(locator.setPosition(PdrPlace("NB", 1), Offset(up.x, up.y)))
        assertEquals(PdrPlace("NB", 1), locator.place)
    }

    /** Napolju: kompas zakrenut 15° (u ruci je bilo ~±10°), GPS (šum ±5 m) drži poziciju blizu stvarne. */
    @Test
    fun gps_keepsDriftingPdrOnTrack() {
        val random = Random(7)
        fun walkEast(withGps: Boolean): Double {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor)) }
            var truth = outdoor
            repeat(60) { i ->
                locator.step(90f - declination + 15f, stepM)
                truth = PointM(truth.x + stepM, truth.y)
                if (withGps && i % 2 == 1) {
                    val noisy = PointM(truth.x + random.nextDouble(-5.0, 5.0), truth.y + random.nextDouble(-5.0, 5.0))
                    locator.onGps(GpsFix(noisy, 8f), tracking = true)
                }
            }
            return distance(locator.position(), truth)
        }
        val withoutGps = walkEast(withGps = false)
        val withGps = walkEast(withGps = true)
        assertTrue("bez GPS-a $withoutGps m", withoutGps > 10)
        assertTrue("sa GPS-om $withGps m", withGps < 6)
    }

    @Test
    fun gps_singleJumpIgnored_persistentJumpTrusted() {
        // Start (ne "Ovde sam" - posle njega se GPS koji se ne slaže ne sluša odmah).
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
            .apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor), measure = false) }
        val far = PointM(outdoor.x, outdoor.y + 60)
        assertNull(locator.onGps(GpsFix(far, 8f), tracking = true))
        assertTrue(distance(locator.position(), outdoor) < 0.01)
        // Prva je već bila sumnjiva; peta zaredom prebacuje.
        val reasons = List(4) { locator.onGps(GpsFix(far, 8f), tracking = true) }
        assertEquals(PlaceReason.GPS_SKOK, reasons.last())
        assertTrue(distance(locator.position(), far) < 0.01)
    }

    /**
     * Teren 23.11.2026, ispred NB-a: "Ovde sam" 19 m ispred ulaza, a GPS (tačnost 4 m) uporno 20 m južnije - tri puta je posle 4-7 s
     * skokom vratio tačku. Posle "Ovde sam" GPS se ne koristi dok se ne složi sa tačkom ili dok se ne pređe 30 m.
     */
    @Test
    fun gps_afterManualMark_ignoredUntilAgreesOrWalkedAway() {
        fun marked() = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
            .apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor)) }
        val offset = 20.0

        // Stoji: GPS ne pomera tačku.
        val standing = marked()
        val wrong = PointM(outdoor.x, outdoor.y + offset)
        assertTrue(List(30) { standing.onGps(GpsFix(wrong, 4f), tracking = true) }.all { it == null })
        assertTrue(distance(standing.position(), outdoor) < 0.01)

        // Hoda, a GPS i dalje pogrešan: najkasnije posle 30 m skok na GPS.
        val walking = marked()
        val jumps = (1..60).filter { i ->
            walking.step(90f - declination, stepM)
            walking.onGps(GpsFix(PointM(outdoor.x + i * stepM, outdoor.y + offset), 4f), tracking = true) == PlaceReason.GPS_SKOK
        }
        assertTrue("skok posle ${jumps.firstOrNull()} koraka", jumps.first() * stepM in 30f..36f)

        // GPS se vratio do tačke: opet se koristi kao i inače.
        val agreed = marked()
        agreed.step(90f - declination, stepM)
        assertNull(agreed.onGps(GpsFix(PointM(outdoor.x + stepM, outdoor.y + 4), 4f), tracking = true))
        assertTrue("GPS povlači tačku", agreed.position().y - outdoor.y > 0.5)
    }

    /** Bez praćenja (nema koraka) pozicija napolju je GPS lokacija. */
    @Test
    fun gps_withoutTracking_followsGps() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { startFromGps(GpsFix(outdoor, 8f)) }
        val there = PointM(outdoor.x + 10, outdoor.y)
        locator.onGps(GpsFix(there, 8f), tracking = false)
        assertTrue(distance(locator.position(), there) < 0.01)
    }

    /**
     * Teren 24.11.2026 (ispred NB-a, zaboravljen Start): "Ovde sam" stojeći, a već prva GPS lokacija (9 m pored) je odnela tačku.
     * Bez praćenja GPS se posle "Ovde sam" koristi tek kad se sam pomeri (korisnik hoda) - ni sporo lutanje GPS-a ne pomera tačku.
     */
    @Test
    fun gps_withoutTracking_afterManualMark_usedOnlyWhenGpsMoves() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor)) }
        repeat(20) { i -> locator.onGps(GpsFix(PointM(outdoor.x + 9 + i * 0.1, outdoor.y), 4f), tracking = false) }
        assertTrue("stoji", distance(locator.position(), outdoor) < 0.01)
        val walked = PointM(outdoor.x + 9, outdoor.y + 11)
        locator.onGps(GpsFix(walked, 4f), tracking = false)
        assertTrue("GPS se pomerio", distance(locator.position(), walked) < 0.01)
    }

    /**
     * Teren 05.10.2026 (NTP, "uđe ali nestane"): posle ulaska GPS par sekundi stoji ispred vrata - to nije izlazak (bilo:
     * ulaz -> GPS izlaz -> ulaz ... 5 puta za 20 s). Tek GPS dalje od zgrade izvodi napolje.
     */
    @Test
    fun gpsJustOutsideWall_afterEntering_noExit_fartherOut_exits() {
        val ntp = campus.building("NTP")!!
        val door = graph.position(node("NTP-0-ULAZ-FTN"))
        /** Tačka napolju, oko vrata, čija je udaljenost od zida NTP-a najbliža [wallM] (i dalja od drugih zgrada). */
        fun outside(wallM: Double): PointM = (0 until 360 step 2).flatMap { a ->
            (1..40).map { r -> PointM(door.x + r * Math.cos(Math.toRadians(a.toDouble())), door.y + r * Math.sin(Math.toRadians(a.toDouble()))) }
        }.filter { p -> campus.buildings.none { it.contains(p) } && campus.buildings.all { it.distanceToWallM(p) >= 3.5 } }
            .minBy { kotlin.math.abs(ntp.distanceToWallM(it) - wallM) }
        val locator = locatorAt(inner("NTP-0-ULAZ-FTN").id)
        // Kao na snimku: GPS 4 m, pa 10 m ispred zgrade (tačnost 3 m).
        for (wallM in listOf(4.0, 10.0)) {
            val near = outside(wallM)
            assertTrue(List(5) { locator.onGps(GpsFix(near, 3f), tracking = true) }.all { it == null })
            assertEquals(PdrPlace("NTP", 0), locator.place)
        }
        val far = outside(20.0)
        assertTrue(PlaceReason.GPS_IZLAZ in List(3) { locator.onGps(GpsFix(far, 3f), tracking = true) })
        assertTrue(locator.place.isCampus)
    }

    /**
     * Teren 10.10.2026, NTP: detektor je od ranije potvrdio "napolju" (GPS tik uz zid, izlazak blokiran), a prva lokacija
     * posle Start-a (poslednja poznata, tačnost 25 m) je izbacila korisnika iz hola. Izlazak samo uz tačnu lokaciju.
     */
    @Test
    fun gpsOutsideConfirmedEarlier_inaccurateFix_noExit() {
        val ntp = campus.building("NTP")!!
        val door = graph.position(node("NTP-0-ULAZ-FTN"))
        fun outside(wallM: Double): PointM = (0 until 360 step 2).flatMap { a ->
            (1..40).map { r -> PointM(door.x + r * Math.cos(Math.toRadians(a.toDouble())), door.y + r * Math.sin(Math.toRadians(a.toDouble()))) }
        }.filter { p -> campus.buildings.none { it.contains(p) } && campus.buildings.all { it.distanceToWallM(p) >= 3.5 } }
            .minBy { kotlin.math.abs(ntp.distanceToWallM(it) - wallM) }
        val locator = locatorAt(inner("NTP-0-ULAZ-FTN").id)
        assertTrue(List(4) { locator.onGps(GpsFix(outside(5.0), 3f), tracking = true) }.all { it == null })
        assertNull(locator.onGps(GpsFix(outside(20.0), 25f), tracking = true))
        // Teren 12.10.2026, NTP: na stepeništu uz staklenu fasadu lokacije tačnosti 19 m i 11,6 m - nije izlazak.
        assertNull(locator.onGps(GpsFix(outside(20.0), 19.2f), tracking = true))
        assertNull(locator.onGps(GpsFix(outside(20.0), 11.6f), tracking = true))
        assertEquals(PdrPlace("NTP", 0), locator.place)
        assertEquals(PlaceReason.GPS_IZLAZ, locator.onGps(GpsFix(outside(20.0), 4f), tracking = true))
    }

    /**
     * Teren 19.10.2026 uveče, NTP S1 P -> III uz staklenu fasadu: GPS je odlutao 25 m na zapad sa tačnošću do 3 m - izlazak sa
     * II sprata. Napolje se izlazi samo sa sprata koji ima ulaz sa kampusa.
     */
    @Test
    fun gpsOutsideOnUpperFloor_noExit() {
        val ntp = campus.building("NTP")!!
        val door = graph.position(node("NTP-0-ULAZ-FTN"))
        val far = (0 until 360 step 2).flatMap { a ->
            (1..60).map { r -> PointM(door.x + r * Math.cos(Math.toRadians(a.toDouble())), door.y + r * Math.sin(Math.toRadians(a.toDouble()))) }
        }.filter { p -> campus.buildings.none { it.contains(p) } && campus.buildings.all { it.distanceToWallM(p) >= 3.5 } }
            .minBy { kotlin.math.abs(ntp.distanceToWallM(it) - 25.0) }
        val upstairs = locatorAt("NTP-2-M595")
        assertTrue(List(8) { upstairs.onGps(GpsFix(far, 3f), tracking = true) }.all { it == null })
        assertEquals(PdrPlace("NTP", 2), upstairs.place)
        val ground = locatorAt(inner("NTP-0-ULAZ-FTN").id)
        assertTrue(List(8) { ground.onGps(GpsFix(far, 3f), tracking = true) }.any { it == PlaceReason.GPS_IZLAZ })
    }

    /**
     * Teren 19.10.2026 uveče, ispred glavnog ulaza AMF-a: "Ovde sam" 10 koraka ispred vrata, 15 s stajanja, a GPS (tačnost
     * 3,5 m, 6 m bliže vratima) je tačku za to vreme preneo do vrata - ulazak prerano. Stojeći GPS ne povlači tačku; tačnija
     * lokacija od same tačke i lokacija posle koraka - da.
     */
    @Test
    fun gpsWhileStandingAfterMark_doesNotPull() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor)) }
        // Do 6 m od oznake - dalji GPS se posle "Ovde sam" uopšte ne koristi ([gps_afterManualMark_ignoredUntilAgreesOrWalkedAway]).
        val gps = PointM(outdoor.x + 5.5, outdoor.y)
        repeat(15) { assertNull(locator.onGps(GpsFix(gps, 3.5f), tracking = true)) }
        assertTrue(distance(locator.position(), outdoor) < 0.01)
        locator.onGps(GpsFix(gps, 1f), tracking = true)
        assertTrue("tačnija lokacija povlači", distance(locator.position(), gps) < 2.0)
        val pulled = locator.position()
        locator.step(magneticAzimuth(outdoor, PointM(outdoor.x, outdoor.y + 10)), stepM)
        val stepped = locator.position()
        locator.onGps(GpsFix(PointM(gps.x + 4, gps.y + 4), 3.5f), tracking = true)
        assertTrue("posle koraka GPS opet povlači", distance(locator.position(), stepped) > 0.1)
        assertTrue(distance(pulled, stepped) > 0.5)
    }

    /** Proba kod kuće (11.10.2026): tačna GPS lokacija daleko van mape kampusa ne izbacuje iz zgrade ni ne pomera tačku. */
    @Test
    fun gpsOffCampusMap_ignored() {
        val home = PointM(-3000.0, 2500.0)
        val inside = locatorAt(inner("NTP-0-ULAZ-FTN").id)
        assertTrue(List(10) { inside.onGps(GpsFix(home, 4f), tracking = true) }.all { it == null })
        assertEquals(PdrPlace("NTP", 0), inside.place)
        val outdoors = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(PointM(200.0, 150.0))) }
        val before = outdoors.position()
        assertTrue(List(10) { outdoors.onGps(GpsFix(home, 4f), tracking = true) }.all { it == null })
        assertTrue(distance(outdoors.position(), before) < 0.01)
    }

    /**
     * Teren 10.10.2026, NTP: izašao kroz glavni ulaz i stajao ispred vrata (beleška, sitni koraci), a GPS je tačku povukao
     * u obris - 33 s posle izlaska "ušao" opet. Kroz ulaz kroz koji je izašao ulazi se samo koracima kroz vrata.
     */
    @Test
    fun exitedThroughDoor_standingOutsideGpsPullsIn_noReentry_walkingIn_enters() {
        val locator = locatorAt(inner("NTP-0-ULAZ").id)
        val (out, _) = locator.passThrough("NTP-0-ULAZ", "K-U-NTP-3")
        assertEquals(PlaceReason.PROLAZ, out.last())
        assertTrue(locator.place.isCampus)
        val door = graph.position(node("K-U-NTP-3"))
        val inward = inwardOf("NTP-0-ULAZ")
        val wall = wallDirection("NTP", door)
        // GPS 4 m u obrisu, 4 m uz zid od vrata; sitni koraci uz zid.
        val pulled = PointM(door.x + inward.x * 4 + wall.x * 4, door.y + inward.y * 4 + wall.y * 4)
        assertTrue(campus.building("NTP")!!.contains(pulled))
        val along = magneticAzimuth(door, PointM(door.x + wall.x, door.y + wall.y))
        val reasons = (1..20).flatMap { i ->
            listOfNotNull(locator.onGps(GpsFix(pulled, 3f), tracking = true), locator.step(along + if (i % 2 == 0) 180f else 0f, 0.3f))
        }
        assertTrue("$reasons", PlaceReason.ULAZ !in reasons)
        assertTrue(locator.place.isCampus)
        // Kroz vrata ka unutra - ulazi.
        val back = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace.CAMPUS, campusOffset(PointM(door.x - inward.x * 3, door.y - inward.y * 3)))
        }
        val walkIn = magneticAzimuth(door, PointM(door.x + inward.x, door.y + inward.y))
        assertTrue(PlaceReason.ULAZ in (1..10).mapNotNull { back.step(walkIn, stepM) })
    }

    /**
     * Teren 17.10.2026, NTP: posle izlaska na glavni ulaz korisnik ide uz zid ka garaži, ~42° od pravca ulaz -> hodnik (kao na
     * snimku: koraci 311-318°, ulaz ~272°) - tačka ne sme opet da uđe. Pravo nazad kroz vrata (~15°) ulazi.
     */
    @Test
    fun exitedThroughDoor_walkingAlongWallAtFortyDegrees_noReentry() {
        val inward = inwardOf("NTP-0-ULAZ")
        val door = graph.position(node("K-U-NTP-3"))
        val walkIn = magneticAzimuth(door, PointM(door.x + inward.x, door.y + inward.y))
        fun exited(): PdrLocator = locatorAt(inner("NTP-0-ULAZ").id).also { l ->
            val (out, _) = l.passThrough("NTP-0-ULAZ", "K-U-NTP-3")
            assertEquals(PlaceReason.PROLAZ, out.last())
            // Okret posle izlaska (kao na snimku: 2 koraka), pa uz zid.
            l.step(walkIn + 180f, stepM)
            l.step(walkIn + 100f, stepM)
        }
        val alongWall = exited()
        val reasons = (1..8).mapNotNull { alongWall.step(walkIn + 42f, stepM) }
        assertTrue("$reasons", PlaceReason.ULAZ !in reasons)
        assertTrue(alongWall.place.isCampus)
        val back = exited()
        assertTrue(PlaceReason.ULAZ in (1..8).mapNotNull { back.step(walkIn + 15f, stepM) })
    }

    /**
     * Teren 10.10.2026, NTP: GPS i PDR su korisnika držali ~9 m od glavnog ulaza (uz zid), pa je kroz vrata i hol tačka
     * "ušla" tek duboko u obrisu - 16 m od vrata, na granu sale 001. Sada na ulaz pored koga je trag prošao, pa koraci od
     * tog mesta kroz zgradu.
     */
    @Test
    fun deepInsideOutline_afterPassingEntrance_entersThereWithLaterSteps() {
        val ntp = campus.building("NTP")!!
        val door = graph.position(node("K-U-NTP-3"))
        val inward = inwardOf("NTP-0-ULAZ")
        val wall = wallDirection("NTP", door)
        val sides = listOf(1.0, -1.0).map { s -> PointM(door.x - inward.x * 3 + wall.x * 8 * s, door.y - inward.y * 3 + wall.y * 8 * s) }
        val start = sides.first { p ->
            val deep = PointM(p.x + inward.x * 22, p.y + inward.y * 22)
            ntp.contains(deep) && ntp.distanceToWallM(deep) >= 16
        }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(start)) }
        val walkIn = magneticAzimuth(door, PointM(door.x + inward.x, door.y + inward.y))
        var steps = 0
        while (locator.place.isCampus) {
            locator.step(walkIn, stepM)
            check(++steps < 60) { "nije ušao" }
        }
        assertEquals(PdrPlace("NTP", 0), locator.place)
        // Od mesta gde je trag prošao pored vrata (3 m ispred njih) do ulaska: koraka * dužina - 3 m kroz vrata.
        val walkedIn = steps * stepM - 3.0
        val inside = graph.position(node("NTP-0-ULAZ"))
        // +2,5 m: od 18.10.2026 hol ima i pravi hodnik uz zid od glavnog ulaza (M380-M1340), pa svi koraci idu punom dužinom
        // (bilo 20,63 m naspram 18,6 + 2).
        assertTrue("${distance(locator.position(), inside)} m od ulaza, hodao ${walkedIn} m", distance(locator.position(), inside) <= walkedIn + 2.5)
        val point = locator.match!!.point
        assertTrue("na hodniku", listOf(point.from, point.to).none { it.type == NodeType.PROSTORIJA || it.type == NodeType.VRATA })
    }

    /**
     * Teren 21.10.2026, AMF −1 i Kula: GPS je unutra odlutao 15+ m van zgrade (tačnost 3,5-10 m) - izlazak odmah posle ulaska,
     * posle "Ovde sam" u hodniku i dok je korisnik bio na spirali Kule. GPS izlazak tek posle 30 m hoda od "Ovde sam" (ili
     * ulaska), i nikad sa stepeništa.
     */
    @Test
    fun gpsOutside_rightAfterMarkInside_noExit_afterWalking_exits() {
        val start = inner("NB-0-ULAZ")
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(placeOf(start), Offset(start.x, start.y))
        }
        assertTrue(List(6) { locator.onGps(GpsFix(outdoor, 5f), tracking = true) }.all { it == null })
        assertEquals(PdrPlace("NB", 0), locator.place)
        // Tamo-nazad od ulaza (tačka ostaje unutra), pa GPS i dalje napolju.
        val outward = magneticAzimuth(graph.position(start), graph.position(node("NB-0-ULAZ")))
        repeat(20) { locator.step(outward + 180f, stepM) }
        repeat(18) { locator.step(outward, stepM) }
        assertEquals(PdrPlace("NB", 0), locator.place)
        assertTrue(PlaceReason.GPS_IZLAZ in List(3) { locator.onGps(GpsFix(outdoor, 5f), tracking = true) })

        // Na spirali Kule (posle starta - hod se ne čeka): nema izlaska.
        val kula = locatorAt("KULA-0-S")
        // Prvi krakovi spirale sa snimka 18.10. (kao u kulaSpiralStairs_fullTurnClockwise_goesUp_counterclockwise_goesDown).
        listOf(263.7, 266.1, 271.2, 269.7, 295.0, 314.5, 328.1, 327.1).forEach { kula.step(it.toFloat(), 0.4f) }
        assertTrue("nije na spirali", kula.onStairs)
        assertTrue(List(6) { kula.onGps(GpsFix(outdoor, 3f), tracking = true) }.all { it == null })
    }

    /** PDR nije video izlaz (stoji kod ulaza), GPS potvrdi napolju -> kampus, na ulazu. */
    @Test
    fun gpsOutside_nearEntrance_exitsThere() {
        val locator = locatorAt(inner("NB-0-ULAZ").id)
        val reasons = List(3) { locator.onGps(GpsFix(outdoor, 5f), tracking = true) }
        assertEquals(PlaceReason.GPS_IZLAZ, reasons.last())
        assertEquals(PdrPlace.CAMPUS, locator.place)
        assertTrue(distance(locator.position(), graph.position(node("K-U-NB-1"))) < 0.01)
    }

    /** Daleko od ulaza: na GPS lokaciji. Nepouzdan GPS u zgradi ne izbacuje napolje. */
    @Test
    fun gpsOutside_farFromEntrance_exitsAtGps() {
        val locator = locatorAt("NB-0-PROLAZ")
        repeat(10) { assertNull(locator.onGps(GpsFix(outdoor, 40f), tracking = true)) }
        assertEquals(PdrPlace("NB", 0), locator.place)
        List(3) { locator.onGps(GpsFix(outdoor, 5f), tracking = true) }
        assertEquals(PdrPlace.CAMPUS, locator.place)
        assertTrue(distance(locator.position(), outdoor) < 0.01)
    }

    /** Ponovljeni koraci (ispravljen smer hoda) se računaju od pozicije pre njih, i u PDR putu za ispravku smera. */
    @Test
    fun redoSteps_replaceEarlierSteps() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace.CAMPUS, campusOffset(outdoor)) }
        val north = -declination
        repeat(3) { locator.step(north + 180f, stepM) }
        locator.step(north, stepM, redoSteps = 3)
        val p = locator.position()
        assertEquals(outdoor.x, p.x, 0.01)
        assertEquals(outdoor.y - 4 * stepM, p.y, 0.01)
        repeat(10) { locator.step(north, stepM) }
        val check = locator.setPosition(PdrPlace.CAMPUS, campusOffset(PointM(outdoor.x, outdoor.y - 14 * stepM)))
        assertEquals(0f, (check as HeadingCheck.Measured).errorDeg, 0.5f)
    }

    // Stepenice (04.10.2026): okret na podestu između dva leta menja sprat, strana okreta je gore ili dole.
    // Od 05.10.2026 NB S i NTP S1-S3 imaju krakove ([StairPath]): tačka ide krakom, preko međupodesta, drugim krakom.

    private val stairs = stairsOf(graph)

    /** Locator na hodniku uz čvor stepeništa [nodeId], pa hod do njega; vraća pravac hodnik -> stepenište. */
    private fun atStairNode(nodeId: String, turns: Map<String, Int> = emptyMap(), paths: List<StairPath> = stairPaths): Pair<PdrLocator, Float> {
        val foot = node(nodeId)
        val corridor = stairs.getValue(stairKey(foot)).corridor(foot)
        val locator = locatorAt(corridor.id, paths).apply { restoreStairTurns(turns) }
        locator.walk(foot.id)
        return locator to magneticAzimuth(graph.position(corridor), graph.position(foot))
    }

    private fun atStairs(key: String, floor: Int, turns: Map<String, Int> = emptyMap(), paths: List<StairPath> = stairPaths) =
        atStairNode(stairs.getValue(key).nodes.getValue(floor).id, turns, paths)

    /**
     * Stepeništa bez crteža krakova sa više od dva sprata više nema (ITC ima krakove od 30.11.2026, ostala bez krakova su između
     * dva sprata) - pravila za njih (strana okreta) se proveravaju na ITC-u bez krakova, kao do tada.
     */
    private val pathsWithoutItc = stairPaths.filterNot { it.stairKey == "ITC/S" }

    /** Putanja stepeništa [key] na spratu [floor] u metrima kampusa (dno naviše, okret, okret, dno naniže). */
    private fun stairPath(key: String, floor: Int, variant: Int = 0): List<PointM> {
        val path = stairPaths.filter { it.stairKey == key && it.floor == floor }[variant]
        return path.points.map { graph.placement(key.substringBefore('/')).toMeters(it.x, it.y) }
    }

    /** Magnetski azimut kraka naviše stepeništa [key] (od dna ka međupodestu). */
    private fun upFlightAzimuth(key: String, floor: Int) = stairPath(key, floor).let { magneticAzimuth(it[0], it[1]) }

    /** Rastojanje tačke [p] od duži [a]-[b] (m). */
    private fun distanceToSegment(p: PointM, a: PointM, b: PointM): Double {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
        return distance(p, PointM(a.x + t * dx, a.y + t * dy))
    }

    /** Let od [first] koraka, okret za [turnDeg] u hodu (4 koraka), let od [second] koraka; razlozi prelaza. */
    private fun PdrLocator.flights(away: Float, turnDeg: Float, first: Int = 10, second: Int = 8): List<PlaceReason> {
        val headings = List(first) { away } + (1..4).map { away + turnDeg * it / 5 } + List(second) { away + turnDeg }
        return headings.mapNotNull { step(it, stepM) }
    }

    /**
     * Teren 05.10.2026 (crtež korisnika): sa podesta I sprata levim krakom gore, iza lifta udesno, desnim krakom na II -
     * tačka ide tim putem, a na novom spratu je na desnom kraku (ranije: na čvoru levog - "pogrešne stepenice").
     */
    @Test
    fun nbStairs_turningRight_goesUp_alongFlights() {
        val (locator, away) = atStairs("NB/S", 1)
        val path1 = stairPath("NB/S", 1)
        // 9 koraka uz krak (12 gazišta): okret pre 60 % kraka nije međupodest (FULL_FLIGHT_STAIRS, 12.10.2026).
        repeat(9) { locator.step(away, stepM) }
        assertEquals(PdrPlace("NB", 1), locator.place)
        assertTrue("na levom kraku", distanceToSegment(locator.position(), path1[0], path1[1]) < 0.1)
        assertTrue("krenuo uz krak", distance(locator.position(), path1[0]) > 1.5)
        // Okret udesno na međupodestu: tačka iza lifta.
        repeat(2) { locator.step(away + 45f * (it + 1), stepM) }
        assertTrue("na međupodestu", distanceToSegment(locator.position(), path1[1], path1[2]) < 0.1)
        val reasons = (List(2) { away + 135f } + List(8) { away + 180f }).mapNotNull { locator.step(it, stepM) }
        assertEquals(listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NB", 2), locator.place)
        assertEquals(StairChange("NB/S", "NB", 1, 2, turn = 1, guessed = false), locator.lastStairChange)
        val path2 = stairPath("NB/S", 2)
        assertTrue("na desnom kraku", distanceToSegment(locator.position(), path2[2], path2[3]) < 0.1)
        assertTrue("bliže dnu desnog kraka", distance(locator.position(), path2[3]) < distance(locator.position(), path2[2]))
        assertEquals(0.3f, locator.lastStepM, 1e-6f)
    }

    /**
     * Teren 12.10.2026 (snimak 175756, NB II -> III): krak, okret ~100° udesno, 5 koraka popreko preko širokog međupodesta
     * (iza lifta), okret do 180°, krak. Tačka je posle 4 koraka pravo vraćena na dno kraka, a niz popreko je bio "let" -
     * sprat se nije promenio.
     */
    @Test
    fun nbStairs_walkAcrossWideLanding_goesUp() {
        val (locator, away) = atStairs("NB/S", 2)
        val headings = List(12) { away } + listOf(15f, 45f, 75f, 95f).map { away + it } + List(5) { away + 98f } +
            listOf(115f, 135f, 150f, 165f).map { away + it } + List(9) { away + 180f }
        val reasons = headings.mapNotNull { locator.step(it, stepM) }
        assertEquals(listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NB", 3), locator.place)
    }

    /** Silazak: sa dna desnog kraka (S-D), okret ulevo -> sprat niže, tačka na levom kraku sprata ispod. */
    @Test
    fun nbStairs_fromDownFlight_turningLeft_goesDown() {
        val (locator, away) = atStairNode("NB-2-S-D")
        assertEquals(listOf(PlaceReason.STEPENICE), locator.flights(away, -180f))
        assertEquals(PdrPlace("NB", 1), locator.place)
        val path1 = stairPath("NB/S", 1)
        assertTrue("na levom kraku I sprata", distanceToSegment(locator.position(), path1[1], path1[0]) < 0.1)
    }

    /** Sa dna levog kraka, a okret ulevo: strana okreta odlučuje (silazak), tačka prelazi na pravi krak. */
    @Test
    fun nbStairs_turningLeft_goesDown() {
        val (locator, away) = atStairs("NB/S", 2)
        assertEquals(listOf(PlaceReason.STEPENICE), locator.flights(away, -180f))
        assertEquals(PdrPlace("NB", 1), locator.place)
        val path1 = stairPath("NB/S", 1)
        assertTrue(distanceToSegment(locator.position(), path1[1], path1[0]) < 0.1)
    }

    /** Posle drugog kraka pravo dalje: sa stepeništa u hol, tačka opet na grafu sprata, korak opet pune dužine. */
    @Test
    fun afterStairs_walkingOut_backOnFloorGraph() {
        val (locator, away) = atStairs("NB/S", 1)
        locator.flights(away, 180f)
        repeat(10) { locator.step(away + 180f, stepM) }
        assertEquals(PdrPlace("NB", 2), locator.place)
        assertNotNull("na grafu", locator.match)
        val downFoot = graph.position(node("NB-2-S-D"))
        assertTrue(distance(locator.position(), downFoot) > 1.0)
        assertEquals(stepM, locator.lastStepM, 1e-6f)
    }

    /**
     * Analiza promašaja 12.10.2026 (NTP II 08.10., NTP P 10.10., NB P 09.10.): korak 70-87° od pravca ka stepeništu je
     * puštao tačku na krak dok je korisnik išao pored stepeništa - sada samo korak do 50° od tog pravca ili pravca kraka.
     */
    @Test
    fun besideStairNode_stepAcross_doesNotClimb() {
        val foot = node("NB-1-S")
        val corridor = stairs.getValue(stairKey(foot)).corridor(foot)
        val footM = graph.position(foot)
        val corridorM = graph.position(corridor)
        val t = (1.0 / distance(footM, corridorM)).coerceAtMost(0.5).toFloat()
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 1), Offset(foot.x + (corridor.x - foot.x) * t, foot.y + (corridor.y - foot.y) * t))
        }
        val toward = magneticAzimuth(corridorM, footM)
        val flight = upFlightAzimuth("NB/S", 1)
        val across = listOf(toward + 70f, toward - 70f).maxBy { abs(angleDiffDeg(it, flight)) }
        assertTrue(abs(angleDiffDeg(across, flight)) > 50f)
        repeat(3) {
            assertNull(locator.step(across, stepM))
            assertNotNull("ušao na stepenište (korak ${it + 1})", locator.match)
        }
        assertEquals(PdrPlace("NB", 1), locator.place)
    }

    /**
     * Silazak sa stepeništa posle drugog kraka (koraci pravo dalje): tačka je na ivici dno kraka - hodnik koliko je tim
     * koracima prešla, ne na dnu kraka (analiza promašaja 12.10.2026, NTP II 08.10.: tačka je ostala na dnu kraka, korisnik je
     * skrenuo hodnikom, posle 3 koraka je opet ušla na krak - 25 m).
     */
    @Test
    fun afterSecondFlight_leavingStraight_pointTowardCorridor() {
        val (locator, away) = atStairs("NB/S", 1)
        locator.flights(away, 180f)
        val downFoot = node("NB-2-S-D")
        val footM = graph.position(downFoot)
        val corridorM = graph.position(stairs.getValue(stairKey(downFoot)).corridor(downFoot))
        var steps = 0
        while (locator.match == null) {
            locator.step(away + 180f, stepM)
            check(++steps < 15) { "nije sišao sa stepeništa" }
        }
        assertEquals(PdrPlace("NB", 2), locator.place)
        assertTrue("na ivici ka hodniku", distanceToSegment(locator.position(), footM, corridorM) < 0.1)
        assertTrue("na dnu kraka: ${distance(locator.position(), footM)} m", distance(locator.position(), footM) > 1.0)
    }

    /**
     * Teren 13.10.2026, NB II -> III: "malo je zakasnelo prešao sa stepenica na ravni deo, nekih 3 koraka kasnije" - posle kraja
     * drugog kraka tačka je stajala na vrhu dok se izlazak ne potvrdi. Sada svaki korak dalje pomera tačku ka hodniku.
     */
    @Test
    fun afterSecondFlight_stepsBeforeExitConfirmed_pointMovesTowardCorridor() {
        val (locator, away) = atStairs("NB/S", 1)
        locator.flights(away, 180f)
        val footM = graph.position(node("NB-2-S-D"))
        val shown = mutableListOf<Double>()
        while (locator.match == null) {
            locator.step(away + 180f, stepM)
            shown += distance(locator.position(), footM)
            check(shown.size < 15) { "nije sišao sa stepeništa" }
        }
        // Poslednja dva koraka pre izlaska (dok se čeka potvrda) već idu od vrha kraka ka hodniku.
        val (a, b) = shown.dropLast(1).takeLast(2)
        assertTrue("pre izlaska: $shown", a > 0.3 && b > a)
    }

    // Znak stepenica iz ubrzanja ([StairGait], analiza 15.10.2026): ~0 po ravnom, ~1 na kraku pri silasku.
    private val flatGait = 0f
    private val stairGait = 1f

    /**
     * Analiza 15.10.2026: pri silasku je tačka ulazila u stepenište medijana 7-8 koraka pre nego što ubrzanje pokaže krak (hod
     * po podestu sprata ka kraku) i ti koraci su je spuštali niz krak. Dok koraci liče na ravan hod, tačka čeka na vrhu kraka.
     */
    @Test
    fun descent_flatStepsOnLanding_pointWaitsAtTopOfFlight() {
        val (locator, _) = atStairNode("NB-2-S-D")
        val path = stairPath("NB/S", 2)
        val down = magneticAzimuth(path[3], path[2])
        repeat(4) { assertNull(locator.step(down, stepM, stairScore = flatGait)) }
        assertTrue("čeka na vrhu kraka", distance(locator.position(), path[3]) < 0.1)
        repeat(3) { locator.step(down, stepM, stairScore = stairGait) }
        val shown = distance(locator.position(), path[3])
        assertTrue("krenuo niz krak: $shown m", shown > 0.4 * distance(path[3], path[2]) * 3 / 11)
        assertTrue("na kraku", distanceToSegment(locator.position(), path[3], path[2]) < 0.1)

        // Bez znaka (džep, nema baze) - kao ranije: tačka kreće odmah.
        val (old, _) = atStairNode("NB-2-S-D")
        repeat(4) { old.step(down, stepM) }
        assertTrue(distance(old.position(), path[3]) > 0.5)
    }

    /**
     * Teren 17.11.2026 (NB P posle ulaska, odredište Čitaonica u AMF-u kroz Kulu): tačka je iz hola dvaput otišla na krak ka
     * suterenu - prvo bez znaka silaska, pa pri skretanju ka Kuli. Kad odredište nije dole (suteren NB-a nema izlaz ni prolaz),
     * krak naniže samo uz znak silaska; sa odredištem u suterenu ili bez odredišta - kao ranije.
     */
    @Test
    fun nbGroundFloor_downFlightAwayFromDestination_onlyWithGait() {
        fun approach(destination: PdrPlace?, gait: Float): PdrLocator {
            val foot = node("NB-0-S-D")
            val corridor = stairs.getValue("NB/S").corridor(foot)
            val locator = locatorAt(corridor.id).apply { this.destination = destination }
            val toStair = magneticAzimuth(graph.position(corridor), graph.position(foot))
            repeat(5) { locator.step(toStair, stepM, timeNs = it * 550_000_000L, stairScore = gait) }
            return locator
        }
        assertFalse("odredište u AMF-u, ravan hod", approach(PdrPlace("AMF", 0), flatGait).onStairs)
        assertFalse("odredište na II spratu NB-a", approach(PdrPlace("NB", 2), flatGait).onStairs)
        assertTrue("odredište u AMF-u, znak silaska", approach(PdrPlace("AMF", 0), stairGait).onStairs)
        assertTrue("odredište u suterenu", approach(PdrPlace("NB", -1), flatGait).onStairs)
        assertTrue("bez odredišta", approach(null, flatGait).onStairs)
    }

    /** Silazak sa II na I, drugi krak; posle [secondSteps] koraka drugog kraka još [after] koraka pravo sa znakom [gait]. */
    private fun descentThenStraight(secondSteps: Int, after: Int, gait: Float?): Pair<PdrLocator, Int?> {
        val (locator, _) = atStairNode("NB-2-S-D")
        val path = stairPath("NB/S", 2)
        val down = magneticAzimuth(path[3], path[2])
        val headings = List(10) { down } + (1..4).map { down - 180f * it / 5 } + List(secondSteps) { down - 180f }
        assertEquals(listOf(PlaceReason.STEPENICE), headings.mapNotNull { locator.step(it, stepM, stairScore = stairGait) })
        assertEquals(PdrPlace("NB", 1), locator.place)
        var left: Int? = null
        for (i in 1..after) {
            locator.step(down - 180f, stepM, stairScore = gait)
            if (locator.match != null) {
                left = i
                break
            }
        }
        return locator to left
    }

    /** Poslednji krak silaska: koraci već liče na ravan hod pre očekivanog broja gazišta - sišao je, tačka izlazi sa stepeništa. */
    @Test
    fun descent_flatStepsBeforeTreadCount_leavesStairs() {
        val (_, flat) = descentThenStraight(secondSteps = 6, after = 10, gait = flatGait)
        // Medijana poslednja 3 koraka: dva koraka po ravnom su dovoljna.
        assertEquals("izlazak na drugom koraku po ravnom", 2, flat)
        // Bez znaka: tek posle preostalih gazišta i 3 koraka pravo.
        val (_, old) = descentThenStraight(secondSteps = 6, after = 15, gait = null)
        assertTrue("bez znaka $old", old!! > 5)
    }

    /** Posle očekivanog broja gazišta koraci i dalje liče na stepenice - krak je duži, tačka još ne izlazi (najviše 4 koraka). */
    @Test
    fun descent_stillStairLikeAfterTreadCount_staysOnStairs() {
        val (onStairs, stillStairs) = descentThenStraight(secondSteps = 11, after = 4, gait = stairGait)
        assertNull("još na stepeništu", stillStairs)
        assertNull(onStairs.match)
        val (_, old) = descentThenStraight(secondSteps = 11, after = 4, gait = null)
        assertEquals(3, old)
    }

    /** Hod do stepeništa i nazad (bez letova) ne menja sprat, a tačka ne kreće uz krak. */
    @Test
    fun toStairsAndBack_noFloorChange() {
        val (locator, away) = atStairs("NB/S", 1)
        val reasons = List(8) { away + 180f }.mapNotNull { locator.step(it, stepM) }
        assertTrue(reasons.isEmpty())
        assertEquals(PdrPlace("NB", 1), locator.place)
        assertNotNull("na grafu", locator.match)
    }

    /**
     * Teren 05.10.2026 (NB I -> III, NTP I -> II): više spratova zaredom, sa zastajanjem na podestu posle prve promene -
     * oba sprata, i tačka na kraju na desnom kraku III sprata.
     */
    @Test
    fun nbStairs_twoFloors_withPauseOnLanding() {
        val (locator, away) = atStairs("NB/S", 1)
        val headings = List(10) { away } + (1..4).map { away + 36f * it } + List(10) { away + 180f } +
            (1..4).map { away + 180f + 36f * it } + List(10) { away } + (1..4).map { away + 36f * it } + List(8) { away + 180f }
        var t = 0L
        val reasons = headings.mapIndexedNotNull { i, h ->
            t += if (i == 10 + 4 + 10 + 4) 3_250_000_000L else 650_000_000L
            locator.step(h, stepM, timeNs = t)
        }
        assertEquals(listOf(PlaceReason.STEPENICE, PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NB", 3), locator.place)
        val path3 = stairPath("NB/S", 3)
        assertTrue(distanceToSegment(locator.position(), path3[2], path3[3]) < 0.1)
    }

    /** NTP S1: strana okreta je iz crteža krakova (gornji red naviše, međupodest desno) - ne uči se, ne pretpostavlja. */
    @Test
    fun ntpStairs_turnFromFlights() {
        val (locator, _) = atStairs("NTP/S1", 2)
        val up = upFlightAzimuth("NTP/S1", 2)
        assertEquals(listOf(PlaceReason.STEPENICE), locator.flights(up, 180f))
        assertEquals(PdrPlace("NTP", 3), locator.place)
        assertEquals(false, locator.lastStairChange!!.guessed)
        assertNull(locator.learnedStairTurns["NTP/S1"])
    }

    /**
     * Teren 09.10.2026 uveče, NTP S1 III -> II -> I -> P (hod-20261009-182930: azimut, vreme u 0,1 s). Na I spratu je okret
     * ka sledećem kraku počinjao postepeno posle kraja kraka od 12 gazišta, pa je tačka izlazila sa stepeništa i I -> P nije
     * prepoznato ("posle toga na prizemlje nije lepo prešao"; NTP krak ima ~14 koraka).
     */
    @Test
    fun ntpStairs_threeFloorsDown_gradualTurnOnLandings() {
        val steps = listOf(
            327 to 8, 326 to 11, 323 to 19, 324 to 26, 325 to 37, 326 to 43, 327 to 50, 328 to 55, 330 to 61, 331 to 67,
            334 to 73, 335 to 80, 335 to 86, 335 to 91, 335 to 98, 335 to 103, 331 to 109, 328 to 115, 318 to 119, 288 to 125,
            257 to 133, 236 to 139, 207 to 147, 183 to 153, 159 to 163, 154 to 169, 154 to 175, 155 to 182, 154 to 188, 153 to 194,
            152 to 200, 151 to 206, 152 to 213, 154 to 219, 155 to 226, 155 to 232, 154 to 238, 150 to 244, 141 to 250, 123 to 257,
            103 to 263, 78 to 269, 54 to 276, 32 to 282, 9 to 289, 348 to 296, 335 to 305, 333 to 311, 334 to 318, 337 to 324,
            337 to 331, 338 to 336, 340 to 342, 338 to 347, 339 to 353, 340 to 359, 338 to 365, 336 to 371, 334 to 376, 329 to 382,
            321 to 386, 304 to 394, 285 to 400, 255 to 406, 228 to 413, 205 to 420, 187 to 427, 173 to 432, 156 to 441, 149 to 447,
            146 to 453, 148 to 459, 149 to 465, 149 to 471, 147 to 477, 149 to 483, 151 to 490, 152 to 496, 152 to 503, 149 to 509,
            142 to 515, 136 to 523, 130 to 528, 116 to 535, 94 to 542, 68 to 549, 43 to 557, 25 to 564, 5 to 572, 350 to 578,
            338 to 588, 332 to 594, 326 to 600, 324 to 607, 326 to 614, 328 to 620, 329 to 626, 329 to 633, 325 to 639, 319 to 646,
            316 to 652, 314 to 659, 309 to 665, 303 to 672, 293 to 677, 276 to 683, 259 to 689, 238 to 695, 219 to 703, 206 to 710,
            187 to 719, 173 to 724, 157 to 733, 150 to 743, 147 to 749, 145 to 756, 144 to 762, 143 to 768, 144 to 775, 147 to 782,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace("NTP", 3), Offset(0.5409f, 0.470082f)) }
        val reasons = steps.mapNotNull { (azimuth, t) -> locator.step(azimuth.toFloat(), 0.75f, timeNs = t * 100_000_000L) }
        assertEquals(List(3) { PlaceReason.STEPENICE }, reasons)
        assertEquals(PdrPlace("NTP", 0), locator.place)
    }

    /**
     * Teren 09.10.2026 uveče, NTP III: "Ovde sam" pored S1, pa hod ka hodniku ~90° od kraka (hod-20261009-182421) - tačka je
     * krenula krakom (prag 100° od smera kraka), korisnik je dvaput ponovo pokrenuo praćenje. Korak bliži smeru ka hodniku
     * nego smeru kraka nije na kraku.
     */
    @Test
    fun besideStairs_walkingTowardCorridor_staysOnFloor() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply { setPosition(PdrPlace("NTP", 3), Offset(0.55188125f, 0.43177563f)) }
        val s1 = graph.position(node("NTP-3-S1"))
        listOf(59, 58).forEach { locator.step(it.toFloat(), 0.75f) }
        // Ranije: prvi korak na krak, drugi nazad na čvor S1, pa opet na krak čim je tačka bila do 1,5 m od njega.
        assertNotNull("na grafu hodnika", locator.match)
        assertTrue("odmakao se od stepeništa", distance(locator.position(), s1) > 1.5)
    }

    /**
     * Prolaz ka Amfiteatrima je sa međupodesta glavnog stepeništa NB (levim krakom gore, iza lifta udesno, pa u prolaz) -
     * i uz grešku kompasa ±20° vodi u Amfiteatre.
     */
    @Test
    fun nbToAmf_fromStairLanding_withCompassError() {
        for (errorDeg in listOf(-20f, 20f)) {
            val (locator, away) = atStairs("NB/S", 0)
            val up = away + errorDeg
            // Krak do podesta: 9 koraka (NB krak ima 12 gazišta; okret pre 60 % kraka nije podest - [PdrLocator] FULL_FLIGHT_STAIRS).
            val headings = List(9) { up } + listOf(up + 45f, up + 90f) + List(4) { up + 90f } + listOf(up + 45f) + List(12) { up }
            val reasons = headings.mapNotNull { locator.step(it, stepM) }
            assertEquals("greška $errorDeg°", PdrPlace("AMF", 0), locator.place)
            assertTrue(PlaceReason.STEPENICE !in reasons)
        }
    }

    /**
     * Teren 03.10.2026 (NB P -> I, AMF 0 -> −1): let ide paralelno hodniku, tačka ne stigne do čvora stepeništa. Let -
     * okret - let koji počinje do 5 m od stepeništa je ipak to stepenište; dalje od stepeništa (šetnja hodnikom) nije.
     */
    @Test
    fun flightsNextToStairs_changeFloor_farAway_doNot() {
        // Let ide pravcem krakova (od 10.10.2026 uslov za stepenište sa nacrtanim krakovima), drugi let bar 9 koraka.
        val axis = upFlightAzimuth("NB/S", 0)
        val near = locatorAt("NB-0-H653_420")
        assertEquals(listOf(PlaceReason.STEPENICE), near.flights(axis, 180f, first = 8, second = 10))
        assertEquals(PdrPlace("NB", 1), near.place)
        // Okret udesno je penjanje: na I sprat se stiže desnim krakom.
        val path1 = stairPath("NB/S", 1)
        assertTrue(distanceToSegment(near.position(), path1[2], path1[3]) < 0.1)
        val far = locatorAt("NB-0-H736_420")
        assertTrue(far.flights(axis, 180f, first = 8, second = 10).isEmpty())
        assertEquals(PdrPlace("NB", 0), far.place)
    }

    /**
     * Teren 10.10.2026, NB I sprat (snimak 12:30:07): hod po holu popreko na krakove, petlja od ~280° udesno, pa hod
     * pravcem kraka - bila je to lažna promena na II sprat. Pa hod tamo-amo pravcem krakova sa kratkim drugim "letom"
     * (8 koraka) - posle prve ispravke lažno I -> P. Ništa od toga nije stepenište.
     */
    @Test
    fun hallNextToStairs_acrossFlightsOrShortSecondRun_noFloorChange() {
        // Azimuti koraka sa snimka (hod-20261010-123007, 119-160 s): izlazak sa stepeništa u hol, hol popreko na krakove,
        // petlja udesno, pravcem kraka, okret ulevo, pa nazad.
        // Od 12.10.2026 (tačka više ne ulazi u granu lifta, pa stigne do kraka) samo do okreta nazad: 10 koraka pravcem kraka,
        // okret ulevo i nazad je na NB isto što i silazak desnim krakom (oba kraka polaze ka severu) - iz azimuta se ne
        // razlikuje. Na snimku (sa vremenom i ispravkom smera) lažne promene nema.
        val azimuths = listOf(
            132.1, 149.9, 160.2, 160.5, 147.2, 127.0, 100.3, 75.3, 60.2, 44.4, 15.3, 350.2, 340.4, 338.6, 338.5, 338.9, 339.0,
            338.7, 337.8, 334.7, 329.7, 333.7, 11.5, 53.7, 109.3, 147.8, 166.7, 172.8, 177.9, 182.6, 191.3, 210.8, 232.9, 244.5,
            252.0, 255.5, 256.9, 257.0, 254.2, 251.1, 250.3, 249.3, 247.0, 238.7,
        )
        val locator = locatorAt("NB-1-H653_423")
        val reasons = azimuths.mapNotNull { locator.step(it.toFloat(), stepM) }
        assertTrue("$reasons", reasons.isEmpty())
        assertEquals(PdrPlace("NB", 1), locator.place)
        // Tamo-amo pravcem krakova, drugi "let" od 8 koraka.
        val axis = upFlightAzimuth("NB/S", 1)
        val back = locatorAt("NB-1-H653_423")
        assertTrue(back.flights(axis, -180f, first = 10, second = 8).isEmpty())
        assertEquals(PdrPlace("NB", 1), back.place)
    }

    /**
     * Sa najnižeg nivoa se može samo gore - i tako se nauči strana okreta stepeništa bez crteža krakova (ITC, od 10.11.2026 iz
     * suterena; Kula je od 18.10.2026 spirala).
     */
    @Test
    fun fromLowestLevel_goesUp_andLearnsTurn() {
        val (locator, away) = atStairs("ITC/S", -1, paths = pathsWithoutItc)
        assertEquals(listOf(PlaceReason.STEPENICE), locator.flights(away, -180f))
        assertEquals(PdrPlace("ITC", 0), locator.place)
        assertEquals(false, locator.lastStairChange!!.guessed)
        assertEquals(-1, locator.learnedStairTurns["ITC/S"])
        // Naučeno važi na drugim spratovima: okret ulevo je gore, udesno dole.
        val (up, awayUp) = atStairs("ITC/S", 2, locator.learnedStairTurns, pathsWithoutItc)
        up.flights(awayUp, -180f)
        assertEquals(PdrPlace("ITC", 3), up.place)
        val (down, awayDown) = atStairs("ITC/S", 2, locator.learnedStairTurns, pathsWithoutItc)
        down.flights(awayDown, 180f)
        assertEquals(PdrPlace("ITC", 1), down.place)
    }

    /**
     * Teren 18.10.2026, Kula P -> I (hod-20261018-111513, 1124-1170 s): kvadratna spirala, krakovi od 3 i 7 gazišta, okret
     * od 90° na svakom ugaonom gazištu - pun krug je sprat (u smeru kazaljke gore). Pa isti krug unazad je silazak.
     */
    @Test
    fun kulaSpiralStairs_fullTurnClockwise_goesUp_counterclockwise_goesDown() {
        // Od 1128.9 s: prvi krak (3 gazišta, ka severu na planu) - na telefonu ga je kapija ([HandlingGate]) delom odbacila
        // (spor polazak); od 1132.7 s drugi krak ka istoku. Do 19.10.2026 test je kretao od 1132.7 s (pun krug bez prvog kraka).
        val azimuths = listOf(
            263.7, 266.1, 271.2, 269.7,
            295.0, 314.5, 328.1, 327.1, 326.0, 326.8, 335.7, 353.4, 23.4,
            49.6, 65.7, 86.5, 116.1, 138.7, 147.8, 148.3, 146.8, 148.0, 170.5, 181.0, 189.3, 210.2, 230.9, 251.3, 264.8, 277.8,
            291.3, 306.8, 326.2, 336.4, 340.4, 346.3, 347.0, 347.7, 346.7, 345.0, 344.1,
        ).map { it.toFloat() }
        val up = locatorAt("KULA-0-S")
        // Na stepeništu je korak kratak (gazište ~0,3 m, na ugaonom gazištu manje) - punom dužinom tačka odluta iz hola.
        val treadM = 0.4f
        assertEquals(listOf(PlaceReason.STEPENICE), azimuths.mapNotNull { up.step(it, treadM) })
        assertEquals(PdrPlace("KULA", 1), up.place)
        assertEquals(1, up.lastStairChange!!.turn)
        assertEquals("tačka posle kruga na hodniku I sprata", true, up.match != null)
        // Silazak istim krakovima unazad (do kraja zapadnog kraka - posle toga je na I spratu hodao hodnikom), pa sa podesta
        // pravo u hodnik (zapad na planu).
        val down = locatorAt("KULA-2-S")
        val stairsOnly = azimuths.subList(0, 22).reversed().map { it + 180f } + List(4) { 150.5f }
        assertEquals(listOf(PlaceReason.STEPENICE), stairsOnly.mapNotNull { down.step(it, treadM) })
        assertEquals(PdrPlace("KULA", 1), down.place)
        assertNotNull("sišao sa spirale u hodnik", down.match)
    }

    /**
     * Teren 19.10.2026 uveče (hod-20261019-173654, 632-721 s): "Ovde sam" na početku prvog kraka Kule, spiralom P -> II
     * (na I spratu zastao i gledao Mapu - smer telefona je šetao), na II par koraka u hodnik, okret, pa spiralom II -> P.
     * Na telefonu: prvi korak ka severu je tačku prebacio na hodnik pored stepeništa, spirala nije ni počela, tačka je
     * krakom ka istoku prošla u NB i nazad, a spratove je davao samo pun krug (I pa nazad P). Azimuti sa snimka uz ispravku
     * smera koja je tada važila (-12,6°).
     */
    @Test
    fun kulaSpiral_fromFirstFlight_upTwoFloorsWithPause_thenBackDown() {
        val azimuths = listOf(
            251.5, 250.5, 291.6, 307.6, 329.3, 338.0, 342.1, 342.3, 343.0, 335.4, 343.6, 5.3, 31.9, 58.5, 84.1, 117.0, 134.0,
            148.0, 157.5, 165.5, 170.5, 177.0, 182.0, 184.9, 187.8, 194.3, 209.1, 225.3, 244.4, 256.7, 297.1, 331.7, 14.2, 4.0,
            333.5, 300.0, 280.1, 277.4, 298.7, 322.4, 340.2, 340.0, 341.5, 349.9, 358.9, 15.8, 42.7, 66.9, 82.8, 98.5, 126.2,
            147.3, 164.0, 170.7, 169.9, 174.3, 186.1, 191.2, 192.2, 185.7, 99.6, 63.3, 15.0, 2.6, 358.4, 358.5, 357.0, 353.7,
            351.1, 340.6, 338.2, 324.1, 297.0, 268.6, 233.9, 213.9, 181.8, 171.6, 161.5, 158.3, 158.5, 154.8, 139.2, 115.4,
            95.9, 93.3, 93.2, 56.7, 14.2, 351.8, 344.0, 342.4, 343.2, 341.3, 336.3, 326.2, 312.2, 276.5, 252.6, 230.8, 211.2,
            185.3, 170.9, 164.1, 163.5, 159.9, 150.5, 139.8, 122.6, 105.2, 96.5, 115.1, 156.1,
        ).map { (it - 12.6).toFloat() }
        val locator = locatorAt("KULA-0-S")
        val places = mutableListOf<PdrPlace>()
        val reasons = azimuths.mapNotNull { a -> locator.step(a, stepM).also { places += locator.place } }
        assertTrue("$reasons", PlaceReason.PROLAZ !in reasons)
        assertEquals("$reasons", List(4) { PlaceReason.STEPENICE }, reasons)
        val floors = places.map { it.floor }
        assertEquals(listOf(0, 1, 2, 1, 0), floors.filterIndexed { i, f -> i == 0 || f != floors[i - 1] })
        assertTrue(places.all { it.buildingId == "KULA" })
    }

    /**
     * Teren 20.10.2026 (hod-20261020-113923, 546-612 s, kula-up / kula-turn): "Ovde sam" uz stepenište Kule na I spratu, spiralom
     * na II (prvi krak 5 koraka - dva kratka i skretanje kroz podest), pa odmah nazad niz spiralu do prizemlja i izlaz u hol.
     * Ranije: tačka je posle prvog kraka sišla sa spirale, na II je okret nazad bio "nov krug" naviše, a od II -> P je prepoznat
     * samo I sprat.
     */
    @Test
    fun kulaSpiral_upOneFloor_thenStraightBackDownTwoFloors() {
        val azimuths = listOf(
            270.8, 283.4, 272.4, 273.0, 280.9, 300.1, 327.2, 343.3, 347.7, 347.9, 349.6, 349.2, 3.5, 23.5, 45.8, 80.2, 118.9,
            133.1, 136.0, 140.4, 146.0, 151.7, 168.6, 203.8, 255.5, 291.6, 339.6, 346.5, 350.3, 344.1, 338.4, 330.4, 320.2, 301.6,
            268.6, 250.5, 229.9, 218.0, 193.2, 167.8, 156.3, 149.2, 150.4, 150.1, 147.4, 142.8, 122.7, 87.9, 67.2, 41.0, 11.2,
            359.5, 341.1, 339.0, 334.4, 326.9, 319.6, 282.9, 267.0, 230.3, 202.6, 180.9, 175.5, 171.7, 159.6, 154.8, 157.9,
            155.5, 140.1, 108.9, 94.1, 84.5, 87.9, 122.0, 164.2, 191.0, 214.0, 235.8, 251.7, 252.9, 257.4, 242.5, 222.3,
        ).map { it.toFloat() }
        val lengths = listOf(
            0.33f, 0.40f, 0.80f, 0.80f, 0.44f, 0.33f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f,
            0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.33f, 0.80f, 0.40f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f,
            0.80f, 0.80f, 0.27f, 0.80f, 0.30f, 0.80f, 0.80f, 0.80f, 0.56f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f,
            0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.32f, 0.19f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f, 0.80f,
            0.80f, 0.80f, 0.80f, 0.80f, 0.75f, 0.24f, 0.80f, 0.80f, 0.62f, 0.80f, 0.80f, 0.53f, 0.80f, 0.28f, 0.80f,
        )
        val locator = locatorAt("KULA-1-S")
        locator.restoreBias(-9.09f, -0.80f)
        val places = mutableListOf<PdrPlace>()
        val reasons = azimuths.indices.mapNotNull { i -> locator.step(azimuths[i], lengths[i]).also { places += locator.place } }
        val floors = places.map { it.floor }
        assertEquals("$reasons", listOf(1, 2, 1, 0), floors.filterIndexed { i, f -> i == 0 || f != floors[i - 1] })
        assertTrue(places.all { it.buildingId == "KULA" })
    }

    /**
     * Teren 22.10.2026 (hod-20261022-153344, 476-527 s, kula-down): sa I sprata Kule od prolaza ka NB nazad do stepeništa i
     * spiralom naniže (suprotno od kazaljke, ~400°) u prizemlje. Tačka je na spiralu ušla tek pri kraju prvog kraka, skretanje
     * ka drugom kraku je proglašeno prilazom (penjanje), pa "nije na spirali" - a ulazak je obrisao okret od prilaza, pa ni pun
     * krug nije promenio sprat ("Ovde sam" na P, tačka na I).
     */
    @Test
    fun kulaSpiral_lateEntryOnDescent_fullTurnStillReachesGroundFloor() {
        val azimuths = listOf(
            339.8, 342.2, 32.5, 73.9, 106.3, 135.5, 150.5, 155.2, 147.5, 132.9, 112.4, 90.4, 74.9, 57.5, 39.1, 12.3, 355.6,
            340.8, 338.1, 339.5, 337.4, 331.2, 321.3, 308.8, 286.2, 265.3, 256.9, 246.0, 235.7, 213.5, 188.9, 173.0, 163.4,
            161.5, 158.6, 153.1, 141.2, 125.7, 105.4, 100.9, 105.2, 121.9, 157.9, 189.3, 204.1, 225.4, 229.5, 235.4, 232.1,
            209.5, 197.9, 194.5, 208.0, 235.8, 268.1,
        ).map { it.toFloat() }
        val lengths = listOf(
            0.36f, 0.81f, 0.23f, 0.45f, 0.72f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.68f, 0.83f, 0.83f, 0.83f, 0.83f,
            0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.62f, 0.32f, 0.83f, 0.83f, 0.83f, 0.81f, 0.83f, 0.83f, 0.83f, 0.83f,
            0.83f, 0.83f, 0.83f, 0.52f, 0.83f, 0.83f, 0.83f, 0.35f, 0.83f, 0.27f, 0.83f, 0.83f, 0.69f, 0.83f, 0.41f, 0.17f, 0.83f,
            0.83f, 0.67f, 0.54f, 0.37f,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 1), Offset(0.6651134f, 0.41730148f), measure = false)
            restoreBias(-15.842942f, 3.5274303f)
        }
        val reasons = azimuths.indices.mapNotNull { i -> locator.step(azimuths[i], lengths[i]) }
        assertEquals("$reasons", PdrPlace("KULA", 0), locator.place)
    }

    /**
     * Teren 27.10.2026 (hod-20261027-111325, 720-744 s, kula-down): "Ovde sam" uz stepenište Kule na I spratu, pa spiralom
     * naniže u prizemlje i u hol. 22 koraka liče na stepenice (znak ~1,2), ali kompas uz okno je izmerio samo ~224°
     * okreta - izlazak u hol (okret nazad) je bio "silazi sa spirale" na I spratu. Azimuti, dužine i znak sa snimka.
     */
    @Test
    fun kulaSpiral_descentWithCompressedTurn_stairGaitReachesGroundFloor() {
        val azimuths = listOf(
            324.7, 322.9, 329.1, 332.3, 332.5, 328.1, 318.3, 299.4, 275.4, 253.6, 232.1, 213.0, 180.4, 167.5, 161.8, 162.8, 161.0,
            153.8, 140.5, 125.7, 107.1, 100.9, 112.3, 136.5, 165.1, 202.3, 232.3, 251.4, 260.4, 253.9, 238.0, 223.5, 214.0, 214.4,
            230.0, 250.1, 258.5, 253.2,
        ).map { it.toFloat() }
        val lengths = listOf(
            0.74f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.54f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f,
            0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.71f, 0.78f, 0.83f, 0.69f, 0.27f, 0.83f, 0.68f, 0.83f, 0.83f, 0.83f,
            0.17f, 0.18f, 0.32f, 0.42f,
        )
        val gait = listOf(
            -0.75f, 0.16f, 0.91f, 1.32f, 0.50f, 1.37f, 1.27f, 1.16f, 0.87f, 1.43f, 0.94f, 1.36f, -0.19f, 1.17f, 1.47f, 1.33f, 1.16f,
            1.74f, 0.35f, 0.33f, 0.97f, 1.68f, 1.35f, 1.35f, -0.05f, -0.42f, 0.58f, 1.15f, -0.53f, -0.12f, -0.49f, 0.43f, -0.32f,
            0.11f, -0.32f, -0.38f, -0.23f, -0.21f,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 1), Offset(0.50215244f, 0.55923605f), measure = false)
            restoreBias(-11.484823f, 4.9795437f)
        }
        val reasons = azimuths.indices.mapNotNull { i -> locator.step(azimuths[i], lengths[i], stairScore = gait[i]) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("KULA", 0), locator.place)
    }

    /** Isti krug bez znaka stepenica (hodnik oko jezgra, kompas kao uz okno) ne menja sprat. */
    @Test
    fun kulaSpiral_compressedTurnWithoutStairGait_staysOnFloor() {
        val azimuths = listOf(
            324.7, 322.9, 329.1, 332.3, 332.5, 328.1, 318.3, 299.4, 275.4, 253.6, 232.1, 213.0, 180.4, 167.5, 161.8, 162.8, 161.0,
            153.8, 140.5, 125.7, 107.1, 100.9, 112.3, 136.5, 165.1, 202.3, 232.3, 251.4, 260.4,
        ).map { it.toFloat() }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 1), Offset(0.50215244f, 0.55923605f), measure = false)
            restoreBias(-11.484823f, 4.9795437f)
        }
        val reasons = azimuths.mapNotNull { locator.step(it, 0.8f, stairScore = -0.2f) }
        assertTrue("$reasons", PlaceReason.STEPENICE !in reasons)
        assertEquals(PdrPlace("KULA", 1), locator.place)
    }

    /** Smer na planu zgrade [buildingId] (0 = gore, sa snimka - kolona "smer" replay-a) u magnetski azimut. */
    private fun planAzimuth(buildingId: String, onPlan: Float): Float =
        onPlan + graph.placement(buildingId).rotationDeg.toFloat() - declination

    /** (smer na planu, dužina, znak stepenica) sa snimka, "smer|dužina|znak" razdvojeno razmakom. */
    private fun steps(recorded: String): List<Triple<Float, Float, Float>> =
        recorded.trim().split(Regex("\\s+")).map { s -> s.split("|").map { it.toFloat() }.let { Triple(it[0], it[1], it[2]) } }

    private data class TimedStep(val onPlan: Float, val lengthM: Float, val gait: Float?, val timeS: Double)

    /** Kao [steps], sa vremenom koraka u sekundama snimka: "smer|dužina|znak|vreme" (znak "-" = nema ga - bez baze, džep). */
    private fun timedSteps(recorded: String): List<TimedStep> =
        recorded.trim().split(Regex("\\s+")).map { s ->
            s.split("|").let { TimedStep(it[0].toFloat(), it[1].toFloat(), it[2].toFloatOrNull(), it[3].toDouble()) }
        }

    private fun PdrLocator.walk(buildingId: String, step: TimedStep): PlaceReason? =
        step(planAzimuth(buildingId, step.onPlan), step.lengthM, timeNs = (step.timeS * 1e9).toLong(), stairScore = step.gait)

    /**
     * Teren 29.10.2026 (hod-20261029-160807, 323-383 s, zadatak 204 -> A1): silazak NB II -> I -> P. Na međupodestu II -> I
     * okret 165° kroz 5 koraka, pa 2,7 s stajanja - pauza pre prve promene je poništavala okret ("vratio se", sprat II).
     * Na međupodestu I -> P okret je proglašen završenim posle 139°, a nastavio se još ~60° na prvim koracima kraka - tačka
     * je to uzela za podest sprata i izašla na I. Korisnik je ručno označio P.
     */
    @Test
    fun nbStairs_pauseOnLandingAndTurnIntoSecondFlight_bothFloorsCounted() {
        val recorded = timedSteps(
            """
            346|0.72|-1.21|323.02 350|0.82|-0.07|323.76 356|0.82|-0.34|324.42 354|0.82|0.27|325.03 353|0.82|0.14|325.59
            353|0.75|0.35|326.20 351|0.82|0.01|326.78 348|0.78|-0.42|327.31 351|0.82|0.05|327.95 354|0.82|0.50|328.71
            351|0.82|0.76|329.29 345|0.82|0.72|329.95 344|0.82|0.30|330.61 343|0.82|0.39|331.25 341|0.82|0.75|331.86
            342|0.82|0.70|332.47 343|0.82|1.15|333.08 331|0.82|1.09|333.64 318|0.82|1.51|334.18 309|0.39|0.83|334.63
            293|0.82|-0.04|335.08 279|0.82|-0.29|335.61 260|0.82|0.31|336.19 249|0.82|0.32|336.81 240|0.82|0.11|337.35
            227|0.52|0.08|338.02 207|0.67|-0.59|338.63 186|0.39|-0.65|339.43 166|0.46|-0.63|342.09 163|0.82|0.30|342.62
            165|0.82|0.41|343.36 166|0.82|0.10|343.99 166|0.82|0.81|344.60 169|0.82|0.51|345.18 176|0.82|0.67|345.80
            178|0.82|0.68|346.33 177|0.82|0.80|346.90 174|0.82|0.83|347.43 170|0.82|0.41|347.97 168|0.82|0.78|348.56
            164|0.22|-0.77|349.01 154|0.82|-0.19|349.57 136|0.82|-0.45|350.18 104|0.82|0.35|350.76 83|0.82|-0.03|351.43
            69|0.19|-0.43|351.69 66|0.82|-0.27|352.09 59|0.76|-0.02|352.69 46|0.82|-0.14|353.30 34|0.82|-0.13|353.93
            30|0.31|-0.42|354.67 31|0.39|-0.92|355.28 23|0.82|-0.52|355.98 5|0.82|-0.55|357.75 358|0.82|0.63|358.31
            355|0.82|0.61|358.97 359|0.82|-0.21|359.65 360|0.82|0.14|360.28 356|0.82|0.35|360.88 350|0.82|0.74|361.52
            349|0.82|0.85|362.15 348|0.82|0.92|362.82 344|0.82|0.26|363.42 331|0.82|0.66|364.03 313|0.82|0.12|364.29
            284|0.82|0.06|365.03 272|0.77|-0.62|365.55 254|0.82|0.02|366.18 249|0.82|0.39|366.78 249|0.82|0.05|367.38
            245|0.82|-0.15|367.99 232|0.82|0.44|368.62 213|0.26|-0.68|369.30 186|0.82|-0.80|370.04 177|0.82|0.95|370.68
            172|0.82|0.40|371.38 175|0.82|0.33|372.02 180|0.82|0.53|372.65 180|0.82|0.57|373.27 179|0.82|0.50|373.90
            178|0.82|0.77|374.55 177|0.82|0.51|375.19 175|0.82|0.57|375.84 169|0.34|0.87|376.39 161|0.82|0.17|377.05
            160|0.82|0.27|377.53 171|0.54|0.50|378.30 180|0.82|-0.48|378.74 190|0.32|-0.89|378.99 192|0.71|-0.63|379.66
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 2), Offset(0.501154f, 0.38216054f), measure = false)
        }
        var routeStartsOnFlight: List<String>? = null
        val reasons = recorded.mapNotNull { s ->
            locator.walk("NB", s).also { if (s.timeS == 331.25) routeStartsOnFlight = locator.routeStarts().map { it.id } }
        }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE, PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NB", 0), locator.place)
        // Na prvom kraku naniže (još II sprat) ruta kreće od dna stepeništa na I, ne od čvora iza korisnika na II. Sa
        // međupodesta II-I nema prolaza.
        assertEquals(listOf("NB-1-S"), routeStartsOnFlight)
        assertTrue(locator.routeStarts().isEmpty()) // sišao sa stepeništa
    }

    /**
     * Teren 30.10.2026 popodne (hod-20261030-165019, 717-756 s, zadatak 307 -> 107): izlazak iz 307 ka jugu (5 koraka),
     * hodnikom ka zapadu (13 koraka), pa na krak naniže ka severu. Sa pravilom širokog međupodesta to je bilo "let - preko
     * podesta - let" (let pre okreta završen u hodniku, 15 koraka pre stepeništa), okret +151° na stranu penjanja - tačka je 3,5
     * s posle ulaska na krak otišla na "IV sprat". Pravi okret na međupodestu (741-747 s) vodi na II.
     */
    @Test
    fun nbStairs_corridorUTurnBeforeDownFlight_notAFloorUp() {
        val recorded = timedSteps(
            """
            201|0.82|-1.26|717.28 199|0.23|-1.02|717.84 199|0.82|0.02|718.68 197|0.51|-0.92|719.38 199|0.54|-1.12|719.86
            208|0.82|-0.57|720.27 232|0.80|-0.63|720.79 258|0.61|-0.24|721.40 268|0.82|-1.40|721.68 281|0.82|-1.49|722.10
            284|0.82|-0.06|722.64 286|0.82|-0.04|723.14 289|0.82|0.26|723.76 295|0.82|0.16|724.30 299|0.82|0.09|724.88
            300|0.82|-0.06|725.44 304|0.82|0.33|726.07 311|0.82|0.15|726.58 320|0.82|0.03|727.23 331|0.82|0.05|727.75
            346|0.82|-0.28|728.43 355|0.82|-0.31|729.08 357|0.82|-0.67|729.61 348|0.82|-0.87|729.87 344|0.26|-0.34|730.18
            359|0.20|-0.99|731.43 4|0.49|-1.41|731.79 11|0.73|-1.33|732.19 12|0.73|-0.92|732.44 20|0.52|-0.36|733.01
            21|0.24|-0.77|734.05 21|0.82|0.45|734.31 21|0.82|-0.21|734.96 22|0.82|0.15|735.60 26|0.82|-0.11|736.30
            26|0.82|-0.10|736.99 24|0.82|0.07|737.63 20|0.82|0.54|738.21 17|0.82|0.18|738.91 13|0.82|0.45|739.44
            9|0.82|0.25|740.14 1|0.82|0.95|740.78 349|0.82|0.33|741.29 325|0.82|-0.34|742.08 306|0.82|-0.28|742.98
            297|0.82|0.11|743.27 288|0.82|0.46|743.73 289|0.82|0.45|744.40 287|0.82|0.67|745.00 280|0.82|0.10|745.79
            267|0.82|-0.34|746.33 248|0.58|0.53|746.89 238|0.82|-1.23|747.15 217|0.82|-0.76|747.82 210|0.82|-0.09|748.21
            203|0.82|0.23|748.65 201|0.82|0.61|749.29 200|0.82|0.65|749.93 198|0.34|0.48|750.20 192|0.82|-0.02|750.62
            192|0.82|0.23|751.27 192|0.82|0.79|751.92 194|0.82|0.21|752.54 196|0.82|0.55|753.15 196|0.82|-0.11|754.03
            195|0.82|0.34|754.71 193|0.82|-0.11|755.32
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 3), Offset(0.63253593f, 0.3488283f), measure = false)
        }
        val floors = recorded.mapNotNull { s -> locator.walk("NB", s)?.let { locator.place.floor } }
        assertEquals(listOf(2), floors)
    }

    /**
     * Teren 30.10.2026 popodne (hod-20261030-165019, 129-141 s, zadatak 106 -> A2): na desnom kraku NB-a naniže sa I sprata
     * ruta kreće i od dna tog kraka (niz krak do međupodesta, pa pravo u stakleni prolaz), ne samo od dna stepeništa u
     * prizemlju - odatle je kartica govorila "Uz stepenice do podesta" i korisnik je sišao u prizemlje.
     */
    @Test
    fun nbDownFlightToGlassPassage_routeAlsoFromFlightFoot() {
        val recorded = timedSteps(
            """
            14|0.24|-0.92|129.34 22|0.19|-0.06|130.23 29|0.82|-0.14|130.94 26|0.82|0.13|131.62 17|0.82|0.53|132.24
            7|0.82|0.21|132.94 358|0.82|0.53|133.54 359|0.82|-0.17|134.19 5|0.82|-0.35|135.09 4|0.82|0.47|135.78
            3|0.82|0.82|136.39 3|0.82|0.72|137.03 359|0.82|0.57|137.67
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 1), Offset(0.48214012f, 0.41756448f), measure = false)
        }
        for (s in recorded) locator.walk("NB", s)
        assertEquals(PdrPlace("NB", 1), locator.place)
        assertEquals(listOf("NB-0-S", "NB-1-S-D"), locator.routeStarts().map { it.id })
    }

    /**
     * Teren 29.10.2026 (836-900 s, zadatak Biblioteka -> F 208): pasarelom na podest F-a, pa I -> II. Hodnik II se nastavlja
     * pravcem poslednjeg kraka - izlazak je tražio niz duži od kraka za 3 koraka, tačka je 12 koraka stajala na stepeništu
     * dok je korisnik hodao ka 208. Posle promene sprata ravan hod (znak) je izlazak.
     */
    @Test
    fun fBlockStairs_flatWalkAlongLastFlight_leavesStairsSoon() {
        val recorded = timedSteps(
            """
            341|0.82|-0.55|847.14 338|0.82|-0.10|847.74 326|0.82|-0.38|848.28 302|0.82|-0.05|848.81 283|0.82|-0.32|849.56
            270|0.82|0.17|850.13 267|0.82|0.18|850.72 267|0.82|0.23|851.36 268|0.82|0.33|852.02 270|0.82|0.66|852.58
            271|0.82|0.11|853.22 273|0.82|0.87|853.76 275|0.82|0.16|854.36 274|0.82|1.10|854.90 273|0.82|-0.05|855.62
            270|0.82|0.52|856.39 258|0.82|-0.19|857.22 232|0.82|-0.29|857.75 195|0.56|-0.95|858.53 160|0.82|-0.30|859.09
            134|0.82|-0.96|859.70 114|0.82|0.18|860.36 100|0.82|-0.13|860.95 93|0.82|0.27|861.59 92|0.82|0.07|862.23
            94|0.82|0.59|862.82 96|0.82|-0.06|863.46 96|0.82|0.65|864.06 96|0.82|0.36|864.71 95|0.82|0.35|865.31
            93|0.82|0.31|865.97 90|0.82|0.37|866.62 85|0.82|0.32|867.30 75|0.82|0.40|868.09 54|0.79|-1.42|868.80
            21|0.82|-0.63|869.36 352|0.82|-1.29|869.99 315|0.82|-0.60|870.51 292|0.82|-0.31|871.14 280|0.82|-0.02|871.72
            275|0.82|0.14|872.33 277|0.82|0.75|872.92 278|0.82|0.45|873.54 280|0.82|0.94|874.13 279|0.82|0.48|874.77
            277|0.82|0.77|875.35 279|0.82|0.54|875.94 283|0.82|0.66|876.52 285|0.82|0.41|877.18 288|0.82|0.51|877.84
            297|0.82|-0.05|878.62 309|0.82|-0.10|879.21 315|0.82|-0.23|879.83 302|0.82|-0.05|880.48 293|0.39|-0.08|881.13
            288|0.39|-1.72|881.39 289|0.82|-0.70|881.70 288|0.82|-0.15|882.32 288|0.82|-0.25|882.93 288|0.82|-0.28|883.54
            288|0.82|-0.33|884.12 286|0.82|-0.54|884.74 282|0.82|-0.16|885.31 281|0.82|-0.32|885.88 281|0.82|-0.13|886.46
            """,
        )
        // Od 31.10.2026 stepenište F-a ima krakove: pasarelom iz AMF-a (odredište na II spratu -> nivo I) na međupodest, pa
        // krakom na I ([PdrLocator] arriveOnFlight). Do tada je test počinjao na čvoru pasarele I sprata.
        val locator = locatorAt(inner("AMF-0-PROLAZ-F").id).apply { destination = PdrPlace("F", 2) }
        locator.walk("AMF-0-PROLAZ-F")
        val azimuth = magneticAzimuth(graph.position(inner("AMF-0-PROLAZ-F")), graph.position(node("AMF-0-PROLAZ-F")))
        var passed = 0
        while (!locator.onStairs) {
            locator.step(azimuth, stepM)
            check(++passed < 60) { "nije prešao pasarelu" }
        }
        assertEquals(PdrPlace("F", 1), locator.place)
        assertTrue(locator.onStairs)
        var leftAt: Double? = null
        val reasons = recorded.mapNotNull { s ->
            locator.walk("F", s).also { if (locator.place.floor == 2 && !locator.onStairs && leftAt == null) leftAt = s.timeS }
        }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("F", 2), locator.place)
        // Ranije tek u 890,5 s (posle 12 koraka hodnikom).
        assertTrue("$leftAt", leftAt != null && leftAt!! <= 885.0)
    }

    /**
     * Teren 29.10.2026 (984-1062 s, zadatak F 208 -> Skriptarnica): hodnikom II do stepeništa, II -> I, pa sa podesta pasarelom
     * u AMF. Pasarela je na suprotnu stranu od hodnika I sprata, pa hod niz nju nije bio "ka hodniku": tačka je 30 s stajala
     * na stepeništu F-a (promašaj u AMF-u 26 m).
     */
    @Test
    fun fBlockStairs_downToLandingThenPasarela_entersAmf() {
        val recorded = timedSteps(
            """
            82|0.82|-1.55|996.04 87|0.82|0.08|996.70 94|0.82|-0.10|997.36 93|0.82|0.27|997.92 89|0.82|-0.05|998.54
            85|0.82|-0.02|999.09 83|0.82|0.33|999.70 82|0.82|0.07|1000.27 81|0.82|0.37|1000.84 81|0.82|0.05|1001.41
            84|0.82|0.31|1002.02 85|0.82|-0.32|1002.59 87|0.82|0.41|1003.18 88|0.82|-0.19|1003.73 87|0.82|0.21|1004.32
            86|0.82|0.07|1004.87 86|0.82|0.01|1005.47 85|0.82|0.01|1006.02 85|0.82|0.17|1006.64 85|0.82|-0.09|1007.19
            85|0.82|-0.02|1007.80 91|0.82|-0.19|1008.39 93|0.82|-0.02|1008.98 95|0.82|-0.12|1009.59 94|0.82|0.01|1010.16
            90|0.82|-0.15|1010.73 90|0.82|0.16|1011.32 92|0.82|-0.06|1011.91 90|0.82|0.09|1012.50 88|0.82|0.10|1013.11
            85|0.82|0.02|1013.67 85|0.82|-0.32|1014.26 83|0.82|0.31|1014.85 82|0.82|0.09|1015.45 86|0.82|0.27|1016.03
            89|0.82|-0.04|1016.62 94|0.82|-0.10|1017.23 99|0.82|-0.23|1017.84 113|0.82|0.28|1018.50 128|0.82|-0.37|1019.10
            138|0.82|-0.35|1019.73 149|0.82|0.01|1020.31 155|0.82|-0.02|1020.99 151|0.82|-0.26|1021.58 140|0.20|-0.91|1022.23
            121|0.82|0.02|1023.01 115|0.82|0.77|1023.69 114|0.82|0.54|1024.33 114|0.82|0.48|1024.98 114|0.82|0.40|1025.60
            115|0.82|0.28|1026.27 116|0.82|0.54|1026.89 119|0.82|0.28|1027.55 122|0.82|0.35|1028.21 123|0.82|0.45|1028.86
            124|0.82|0.29|1029.49 131|0.82|0.48|1030.15 142|0.82|0.73|1030.74 159|0.82|0.34|1031.31 185|0.18|-0.89|1031.92
            210|0.82|-0.92|1032.58 235|0.43|-0.99|1033.18 261|0.82|-1.05|1034.01 278|0.82|-0.32|1034.58 290|0.82|0.12|1035.28
            292|0.82|0.07|1035.90 292|0.82|0.41|1036.50 294|0.82|0.62|1037.09 296|0.82|0.83|1037.66 299|0.82|0.25|1038.27
            305|0.82|-0.01|1038.91 307|0.82|0.60|1039.51 306|0.82|0.30|1040.10 307|0.82|0.63|1040.68 310|0.82|0.87|1041.30
            319|0.82|1.19|1041.89 333|0.80|0.33|1042.36 357|0.82|-0.77|1043.01 19|0.82|-0.73|1043.61 42|0.51|-1.02|1044.21
            69|0.78|-1.09|1044.95 85|0.64|-0.73|1045.61 102|0.38|-1.26|1046.16 112|0.82|-0.30|1046.88 118|0.82|0.75|1047.53
            120|0.82|0.35|1048.11 121|0.82|0.12|1048.82 120|0.82|0.45|1049.41 119|0.82|0.61|1050.05 118|0.82|0.70|1050.63
            119|0.82|0.74|1051.29 119|0.82|0.46|1051.87 119|0.82|0.49|1052.50 122|0.82|0.19|1053.11 131|0.82|0.19|1053.80
            142|0.82|0.24|1054.40 152|0.82|-0.17|1054.84 165|0.82|0.02|1055.38 176|0.82|0.02|1055.98 189|0.82|-0.07|1056.52
            201|0.82|0.10|1057.13 205|0.82|-0.15|1057.67 205|0.82|-0.31|1058.26 204|0.82|-0.45|1058.81 203|0.82|0.12|1059.37
            204|0.82|0.01|1059.93 110|0.82|-0.17|1060.49 107|0.82|0.24|1061.07 106|0.82|-0.11|1061.61
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("F", 2), Offset(0.101794146f, 0.49434122f), measure = false)
        }
        // Poslednja tri koraka su na snimku već u Amfiteatrima (pravac u ravni plana AMF-a; F je zakrenut za 90°).
        val reasons = recorded.mapNotNull { locator.walk(if (it.timeS >= 1060.4) "AMF" else "F", it) }
        assertTrue("$reasons", reasons.first() == PlaceReason.STEPENICE && PlaceReason.PROLAZ in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 31.10.2026 (hod-20261031-112449, 274-300 s, zadatak 106 -> A2): NB I sprat, desnim krakom naniže na međupodest i
     * pravo u stakleni prolaz ka Amfiteatrima (9 koraka posle kraja kraka). Prolaz je tada bio samo za rutu - tačka je stala na
     * podestu, pa se vratila na vrh kraka (I sprat); korisnik: "tačka ostala zaglavljena na stepenicama".
     */
    @Test
    fun nbFirstFloor_downFlightStraightIntoGlassPassage_entersAmf() {
        val recorded = timedSteps(
            """
            354|0.39|-1.21|274.37 354|0.82|-0.50|274.70 355|0.40|-0.35|275.67 355|0.82|-1.28|276.36 358|0.61|0.09|277.54
            359|0.82|-0.76|278.41 358|0.82|-0.48|279.06 359|0.82|-0.18|279.68 2|0.82|0.04|280.29 2|0.82|0.09|280.92
            2|0.82|-0.10|281.48 359|0.82|-0.00|282.38 354|0.82|0.23|283.02 355|0.82|0.64|283.68 357|0.82|0.68|284.29
            356|0.82|0.11|284.97 354|0.82|0.69|285.55 354|0.82|0.92|286.17 355|0.82|0.69|286.75 355|0.82|0.94|287.33
            356|0.82|0.65|287.96 355|0.82|-0.01|288.44 353|0.82|0.45|288.87 349|0.82|-0.11|289.49 349|0.82|0.03|290.13
            351|0.82|0.18|290.77 354|0.82|-0.51|291.34 356|0.82|0.22|291.92 356|0.82|-0.17|292.49 354|0.82|0.13|293.12
            351|0.82|-0.42|293.71 350|0.42|-0.15|294.39 352|0.44|-0.89|295.04 356|0.82|-0.31|295.95 353|0.82|0.05|296.73
            352|0.82|0.41|297.43 357|0.82|0.13|298.21 0|0.82|0.24|298.88 0|0.82|0.54|299.57
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 1), Offset(0.532f, 0.42909f), measure = false)
            destination = PdrPlace("AMF", 0)
        }
        val reasons = recorded.mapNotNull { locator.walk("NB", it) }
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons && PlaceReason.STEPENICE !in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 12.11.2026 (hod-20261112-115056, 0-52 s, zadatak 205 -> A1): praćenje uključeno na II spratu kod stepeništa (bez hoda po
     * ravnom - znaka stepenica nema), II -> I, okret na podestu sprata ka desnom kraku, niz krak i pravo u stakleni prolaz. Smer kraka je
     * uzet usred okreta (27°, krak ~340°), pa je hod pravo kroz međupodest proglašen okretom i tačka vraćena na vrh kraka; zatim je bez
     * znaka prolaz čekao zauvek - tačka je 50 s stajala na međupodestu ("Tačka nije skrenula u prolaz").
     */
    @Test
    fun nbFirstFloor_noGaitBaseline_downFlightIntoGlassPassage_entersAmf() {
        val recorded = timedSteps(
            """
            327|0.82|-|0.27 324|0.82|-|0.57 320|0.82|-|1.18 320|0.82|-|1.89 323|0.82|-|2.52
            325|0.82|-|3.13 324|0.82|-|3.82 324|0.82|-|4.49 320|0.25|-|4.95 303|0.82|-|5.52
            278|0.82|-|6.18 251|0.82|-|6.93 232|0.82|-|7.65 223|0.82|-|8.25 209|0.82|-|8.96
            194|0.82|-|9.65 180|0.24|-|10.21 158|0.82|-|11.06 145|0.82|-|11.70 141|0.82|-|12.31
            151|0.82|-|12.95 151|0.82|-|13.57 143|0.82|-|14.18 136|0.82|-|14.44 130|0.82|-|14.82
            129|0.82|-|15.43 132|0.82|-|16.07 134|0.82|-|16.72 137|0.82|-|17.30 135|0.82|-|17.75
            125|0.82|-|18.31 102|0.82|-|18.96 79|0.82|-|19.57 55|0.82|-|20.18 39|0.82|-|20.83
            27|0.41|-|21.50 14|0.82|-|22.14 2|0.82|-|22.95 348|0.82|-|23.59 343|0.82|-|24.19
            344|0.82|-|24.76 346|0.82|-|25.47 345|0.82|-|26.13 340|0.82|-|26.72 335|0.82|-|27.34
            332|0.82|-|27.89 330|0.82|-|28.45 329|0.82|-|28.99 329|0.82|-|29.49 326|0.82|-|30.00
            327|0.82|-|30.64 328|0.82|-|31.29 329|0.82|-|31.96 329|0.48|-|32.57 327|0.82|-|33.21
            325|0.82|-|33.85 323|0.82|-|34.50 322|0.82|-|35.22 323|0.82|-|35.81 329|0.82|-|36.76
            333|0.82|-|37.34 338|0.82|-|37.99 339|0.82|-|38.59 339|0.82|-|39.25 339|0.82|-|39.81
            339|0.82|-|40.49 338|0.82|-|41.15 337|0.82|-|41.86 337|0.82|-|42.54 335|0.82|-|43.23
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 2), Offset(0.496f, 0.28f), measure = false)
            destination = PdrPlace("AMF", 0)
        }
        val reasons = recorded.mapNotNull { locator.walk("NB", it) }
        assertEquals("$reasons", PlaceReason.STEPENICE, reasons.first())
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons && reasons.count { it == PlaceReason.STEPENICE } == 1)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 13.11.2026 (hod-20261113-094747, 416-495 s, zadatak 205 -> A1): II -> I, okret na podestu sprata, niz krak i 13 koraka pravo
     * u stakleni prolaz. Znak postoji (ravan hod pre stepenica), ali je medijana u prolazu 0,4-0,7 (na kraju prolaza su stepenice naniže
     * ka A1), pa prolaz nije puštan - tačka je stajala na međupodestu i vraćena na vrh kraka ("Tačka nikako nije mogla da uđe u
     * prolaz"). Odredište u AMF-u je dovoljno i uz znak.
     */
    @Test
    fun nbFirstFloor_gaitNotFlatInGlassPassage_destinationInAmf_entersAmf() {
        val recorded = timedSteps(
            """
            297|0.39|-0.32|416.46 297|0.18|-0.71|424.44 298|0.29|-0.82|425.04 290|0.78|-0.89|425.29 295|0.23|-0.08|425.76
            297|0.80|0.60|426.42 291|0.80|0.30|427.15 286|0.80|0.38|427.61 300|0.80|1.03|428.21 305|0.80|0.60|428.79
            310|0.80|0.56|429.37 309|0.80|0.69|429.94 313|0.80|0.97|430.45 325|0.80|0.47|431.15 336|0.80|0.63|431.81
            344|0.80|0.11|432.27 355|0.67|0.29|432.86 357|0.80|0.40|433.64 358|0.50|0.44|434.17 0|0.80|0.48|434.42
            3|0.80|0.82|435.00 360|0.80|1.30|435.55 356|0.80|1.24|436.06 353|0.80|1.67|436.60 351|0.80|0.63|437.24
            351|0.80|0.95|437.77 350|0.80|1.23|438.34 339|0.80|1.28|438.90 325|0.80|0.85|439.53 309|0.80|1.14|439.92
            295|0.80|0.62|440.42 283|0.80|0.48|440.96 271|0.80|0.73|441.55 256|0.80|0.52|442.09 237|0.80|0.69|442.71
            221|0.39|0.17|443.29 200|0.80|0.48|444.05 189|0.80|1.55|444.64 181|0.80|0.69|445.24 176|0.80|1.27|445.87
            171|0.80|1.58|446.45 166|0.80|1.47|447.07 164|0.80|1.20|447.65 162|0.80|0.88|448.22 159|0.80|1.08|448.84
            156|0.80|1.54|449.42 156|0.80|1.46|449.92 148|0.80|0.30|450.38 132|0.80|0.95|450.86 108|0.80|0.79|451.36
            82|0.80|0.89|451.94 61|0.80|0.41|452.52 45|0.62|-0.11|453.16 33|0.80|-0.03|453.76 15|0.80|0.05|454.62
            7|0.80|1.06|455.16 8|0.34|0.85|455.44 10|0.80|0.80|455.77 6|0.80|1.09|456.32 3|0.80|1.43|456.88
            360|0.80|1.35|457.44 358|0.80|1.28|458.00 356|0.80|1.02|458.56 351|0.80|1.60|459.13 348|0.80|1.35|459.63
            347|0.54|0.70|459.89 347|0.80|1.41|460.16 345|0.80|1.40|460.59 350|0.80|0.11|461.12 351|0.80|0.64|461.79
            348|0.80|0.17|462.32 349|0.80|0.79|462.93 352|0.80|0.70|463.45 353|0.80|0.63|464.04 355|0.80|0.56|464.64
            0|0.80|0.37|465.30 10|0.80|0.51|465.82 14|0.80|0.44|466.42 10|0.80|0.32|467.27 7|0.80|0.96|467.90
            4|0.80|1.03|468.58 3|0.80|1.08|469.21 4|0.80|0.99|469.92 4|0.80|1.27|470.53 7|0.80|0.40|471.22
            8|0.80|0.82|471.85 6|0.80|0.80|472.59 10|0.80|0.82|473.23 15|0.80|0.52|474.00 18|0.80|0.52|474.56
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 2), Offset(0.6030458f, 0.39227045f), measure = false)
            destination = PdrPlace("AMF", 0)
        }
        val reasons = recorded.mapNotNull { locator.walk("NB", it) }
        assertEquals("$reasons", PlaceReason.STEPENICE, reasons.first())
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons && reasons.count { it == PlaceReason.STEPENICE } == 1)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 13.11.2026 (hod-20261113-094747, 646-670 s, F 010 posle Skriptarnice; pasarela AMF -> F je u grafu 2,5 m): posle 1,5 m
     * korisnik je skrenuo ~110° ulevo niz krak ka F prizemlju. Koraci u stranu nisu povećavali pređeno, pa se tačka vratila u AMF i
     * stajala na vratima pasarele do "Ovde sam" na dnu kraka F. Skretanje pred krajem prolaza ga završava.
     */
    @Test
    fun pasarelaToF_turnNearEnd_staysInF() {
        val recorded = timedSteps(
            """
            233|0.80|0.19|646.33 236|0.80|0.23|646.89 240|0.80|-0.08|647.49 244|0.80|0.30|648.02 243|0.80|0.12|648.59
            248|0.80|0.20|649.16 252|0.80|-0.40|649.77 259|0.80|-0.05|650.33 262|0.80|0.05|650.90 264|0.80|-0.01|651.48
            263|0.80|0.13|652.06 264|0.80|-0.08|652.62 261|0.80|-0.03|653.23 263|0.80|-0.22|653.82 262|0.80|0.12|654.43
            262|0.80|0.03|655.07 253|0.80|0.28|655.69 234|0.80|0.11|656.31 301|0.80|-0.87|657.06 276|0.80|-0.27|657.78
            262|0.80|-0.27|658.66 163|0.80|0.26|659.30 162|0.80|0.74|659.90 169|0.80|0.38|660.54 173|0.80|-0.17|661.33
            175|0.80|-0.05|662.01 179|0.80|0.48|662.62 179|0.70|0.50|663.15 174|0.80|-0.45|663.41 173|0.80|0.36|664.02
            174|0.80|0.02|664.71 172|0.80|0.37|665.34 175|0.80|0.10|666.07 184|0.80|-0.07|666.74 192|0.80|0.12|667.35
            """,
        )
        // Slobodna PDR pozicija iz replay-a (645,8 s, metri kampusa) - ~2 m istočnije od tačke na grafu.
        val (x, y) = graph.placement("AMF").toRelative(PointM(353.01, 157.87))
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", 0), Offset(x, y), measure = false)
            destination = PdrPlace("F", 0)
        }
        // Smer je prepisan iz replay-a stare verzije, na planu zgrade u kojoj je tačka tada bila: 657-659 s F (plan F je zakrenut 90° u
        // odnosu na AMF), inače AMF.
        val reasons = recorded.mapNotNull { locator.walk(if (it.timeS in 657.0..659.0) "F" else "AMF", it) }
        assertEquals("$reasons", listOf(PlaceReason.PROLAZ), reasons.distinct())
        assertEquals(PdrPlace("F", 0), locator.place)
    }

    /**
     * Teren 25.11.2026 (hod-20261125-153900, 431-448 s, AMF -> F 006): pasarelom na međupodest pa niz krak u prizemlje. Tačka je 10 koraka
     * stajala na ravnoj vezi kod pasarele, pa preskočila 8 m u hol - sada silazi krakom, gazište po gazište.
     */
    @Test
    fun pasarelaToFGroundFloor_goesDownTheFlight() {
        val recorded = timedSteps(
            """
            272|0.79|0.10|431.22 269|0.79|-0.01|431.79 265|0.79|0.21|432.37 268|0.79|0.17|432.97 272|0.79|0.20|433.56
            276|0.79|-0.27|434.26 274|0.79|-0.16|434.79 264|0.79|0.18|435.39 345|0.79|-0.02|435.98 339|0.75|0.03|436.65
            330|0.75|-0.06|437.33 315|0.75|0.13|437.96 296|0.33|-0.53|438.83 280|0.58|-0.46|439.29 267|0.75|-0.51|440.21
            263|0.75|-0.15|440.89 263|0.75|0.45|441.51 259|0.75|-0.57|441.77 254|0.75|0.05|442.39 255|0.75|-0.00|443.31
            261|0.75|-0.27|444.02 267|0.75|0.72|444.70 270|0.75|0.81|445.41 275|0.75|0.40|446.05 279|0.75|0.62|446.70
            281|0.75|0.44|447.39 282|0.75|0.74|447.93
            """,
        )
        val (x, y) = graph.placement("AMF").toRelative(PointM(355.42, 164.55))
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", 0), Offset(x, y), measure = false)
            destination = PdrPlace("F", 0)
        }
        for (s in recorded) {
            locator.walk(if (s.timeS >= 435.9) "F" else "AMF", s)
            if (s.timeS in 437.0..447.0) {
                assertTrue("${s.timeS}: na kraku", locator.onStairs)
                assertEquals(PdrPlace("F", 0), locator.place)
                assertEquals("${s.timeS}: ruta sa dna kraka", listOf("F-0-S"), locator.routeStarts().map { it.id })
            }
        }
        assertTrue("na dnu kraka", distance(locator.position(), graph.position(node("F-0-S"))) < 2.0)
    }

    /**
     * Replay 18.10.2026 (hod-20261018-111513, 912-925 s): pasarelom do F-a, okret i nazad u AMF. Na međupodestu se silazak krakom ne
     * sme nametnuti - dva koraka nazad ka pasareli vraćaju tačku na njena vrata.
     */
    @Test
    fun pasarelaToF_turnsBackOnLanding_returnsToAmf() {
        val recorded = timedSteps(
            """
            279|0.75|0.05|912.20 273|0.75|0.25|912.91 269|0.75|-0.51|913.61 269|0.75|0.11|914.32 270|0.75|-0.21|915.01
            270|0.75|-0.28|915.77 274|0.75|-0.40|916.44 275|0.71|-0.38|917.29 358|0.72|-0.30|918.16 260|0.73|-0.88|919.91
            215|0.75|-0.45|920.61 191|0.75|-0.21|921.35 185|0.75|-0.32|922.04 183|0.75|-0.16|922.73 182|0.75|0.03|923.45
            92|0.75|0.06|924.11 89|0.75|-0.14|924.77 87|0.75|-0.05|925.41
            """,
        )
        val (x, y) = graph.placement("AMF").toRelative(PointM(354.19, 165.32))
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", 0), Offset(x, y), measure = false)
        }
        val reasons = recorded.mapNotNull { locator.walk(if (it.timeS in 918.0..924.0) "F" else "AMF", it) }
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
        assertFalse(locator.onStairs)
    }

    /**
     * Teren 25.11.2026 (hod-20261125-153900, 293-318 s, Kula -> Biblioteka): put kroz trem je u grafu 8 koraka kraći, pa je tačka srednji krak
     * prešla dok je korisnik još hodao tremom i u hodniku −1 bila 12 m ispred. Dok je hod po ubrzanju ravan, tačka čeka na međupodestu.
     */
    @Test
    fun kulaToAmf_throughPorch_flatGait_waitsOnLandingBeforeMiddleFlight() {
        val recorded = timedSteps(
            """
            22|0.82|-0.30|293.45 14|0.82|-0.12|294.03 4|0.82|-0.21|294.66 7|0.82|0.06|295.21 16|0.82|-0.52|295.76
            17|0.82|-0.41|296.32 11|0.82|-0.18|296.89 7|0.82|-0.31|297.45 7|0.82|-0.11|298.02 6|0.82|-0.45|298.59
            3|0.82|-0.06|299.17 1|0.79|-0.17|299.73 0|0.79|-0.22|300.30 360|0.79|-0.32|300.88 359|0.79|0.20|301.43
            358|0.79|-0.17|302.01 357|0.79|0.04|302.56 356|0.79|-0.11|303.13 353|0.79|0.20|303.71 350|0.79|-0.24|304.29
            350|0.79|-0.07|304.84 350|0.79|-0.25|305.39 350|0.79|-0.04|305.95 351|0.79|-0.37|306.55 355|0.79|0.10|307.15
            2|0.79|-0.21|307.79 7|0.79|-0.29|308.48 9|0.59|-0.49|309.09 14|0.79|-0.21|309.35 12|0.79|0.48|309.90
            14|0.79|0.77|310.48 16|0.79|0.33|311.13 17|0.79|0.25|311.77 17|0.79|-0.03|312.47 16|0.79|0.08|313.26
            """,
        )
        val (x, y) = graph.placement("KULA").toRelative(PointM(385.12, 133.54))
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 0), Offset(x, y), measure = false)
            destination = PdrPlace("AMF", -1)
        }
        for (s in recorded) {
            locator.walk(if (s.timeS >= 299.0) "AMF" else "KULA", s)
            if (s.timeS in 306.0..309.5) {
                assertTrue("${s.timeS}: na podestu", locator.onStairs)
                assertTrue("${s.timeS}", distance(locator.position(), graph.position(node("AMF-m1-PODEST-S1"))) < 1.0)
            }
        }
        assertTrue("na kraku", locator.onStairs)
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Teren 27.11.2026 (hod-20261127-100726, 277-305 s, Kula -> Biblioteka, "5 m ispred"): na podestu znak 0,2-0,35 (nije ravan po
     * [DESCENT_FLAT_SCORE]), pa je krak počeo odmah, a posle 5 od 13 gazišta tri koraka sa znakom −0,1..−0,7 su uzeta za "sišao ranije" - izlazak
     * u 293,6 s, tačka 9 m iza vrata Biblioteke kad je korisnik stigao do njih. Iz trema krak ide do kraja.
     */
    @Test
    fun kulaToAmf_throughPorch_middleFlightNotCutShortByFlatGait() {
        val recorded = timedSteps(
            """
            343|0.80|-0.16|277.36 345|0.82|-0.36|277.82 343|0.82|-0.23|278.15 345|0.82|0.31|278.70 349|0.82|0.34|279.24
            349|0.82|0.25|279.78 357|0.82|0.49|280.33 4|0.82|0.31|280.88 4|0.82|0.12|281.43 358|0.82|0.32|282.00
            346|0.79|0.64|282.54 340|0.79|0.32|283.10 339|0.79|0.60|283.64 345|0.79|0.16|284.18 348|0.79|0.15|284.75
            347|0.79|0.19|285.31 343|0.79|0.72|285.84 347|0.79|0.31|286.40 351|0.79|0.29|286.97 353|0.79|0.21|287.51
            355|0.79|0.09|288.08 356|0.79|0.23|288.64 358|0.79|0.27|289.18 356|0.79|0.37|289.76 353|0.79|0.13|290.32
            351|0.35|-0.08|290.90 351|0.70|-0.10|291.51 349|0.79|-0.65|292.41 344|0.79|0.15|292.97 338|0.79|-0.16|293.63
            335|0.79|0.23|294.23 338|0.79|-0.02|294.89 345|0.79|0.13|295.48 347|0.79|0.31|296.10 347|0.79|0.57|296.76
            350|0.79|0.10|297.48 353|0.73|0.04|298.13 356|0.79|-0.07|298.83 354|0.79|0.33|299.57 348|0.79|0.32|300.31
            349|0.79|0.09|300.84 4|0.53|0.36|301.38 17|0.79|-0.02|302.14 19|0.19|-0.79|302.97 17|0.46|-1.61|303.78
            18|0.22|-0.78|304.72
            """,
        )
        val (x, y) = graph.placement("KULA").toRelative(PointM(385.12, 133.54))
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 0), Offset(x, y), measure = false)
            destination = PdrPlace("AMF", -1)
        }
        for (s in recorded) {
            locator.walk(if (s.timeS >= 282.0) "AMF" else "KULA", s)
            if (s.timeS in 293.0..296.5) assertTrue("${s.timeS}: na kraku", locator.onStairs)
        }
        assertEquals(PdrPlace("AMF", -1), locator.place)
        // Korisnik je "Ovde sam" dodirnuo na vratima Biblioteke (307,5 s).
        assertTrue(distance(locator.position(), graph.position(node("AMF-m1-H257_154"))) < 4.0)
    }

    /**
     * Teren 25.11.2026 (hod-20261125-153900, 688-713 s, A2 -> Biblioteka): AMF S1 levim bočnim krakom, tačka je krak završila 4 koraka pre
     * korisnika (znak 0,7-1,1) i izašla u trem ka Kuli, pa se na podest vratila tek 10 s kasnije. Znak stepenica je drži na kraju kraka.
     */
    @Test
    fun amfS1_downSideFlight_stillOnStairs_doesNotLeaveIntoPorch() {
        val recorded = timedSteps(
            """
            155|0.79|-0.66|688.08 156|0.79|0.24|688.75 161|0.79|-0.16|689.40 158|0.79|-0.21|690.00 154|0.79|0.33|690.59
            152|0.79|-0.69|690.85 158|0.79|0.09|691.24 154|0.79|-0.14|691.78 151|0.79|0.12|692.33 145|0.79|0.19|692.91
            140|0.79|-0.25|693.55 146|0.79|-0.07|694.64 152|0.79|0.36|695.32 156|0.79|0.74|695.98 155|0.79|0.30|696.59
            152|0.79|0.56|697.19 150|0.79|0.41|697.87 149|0.79|0.50|698.48 146|0.79|0.89|699.06 142|0.79|0.73|699.66
            138|0.79|1.09|700.23 132|0.79|1.07|700.77 129|0.79|0.70|701.29 120|0.79|0.76|701.75 105|0.79|-0.07|702.29
            87|0.26|-1.09|702.70 58|0.79|-0.67|703.03 36|0.79|-0.58|703.66 14|0.79|-0.79|704.33 350|0.62|0.24|704.77
            339|0.79|-0.66|705.15 333|0.79|0.45|705.85 328|0.79|0.23|706.45 322|0.79|0.74|707.08 325|0.79|0.17|707.78
            337|0.79|0.36|708.50 341|0.79|0.51|709.29 342|0.79|0.73|709.94
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", 0), Offset(0.22922164f, 0.59592134f), measure = false)
            destination = PdrPlace("AMF", -1)
        }
        for (s in recorded) {
            locator.walk("AMF", s)
            if (s.timeS in 692.0..701.8) assertTrue("${s.timeS}: na kraku", locator.onStairs)
        }
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Teren 26.11.2026 (hod-20261126-155549, 459-484 s, A2 -> Biblioteka): AMF S1 levim bočnim krakom, pa na podestu postepen okret ulevo
     * ka srednjem kraku (157° -> 135° -> 116° -> 92°, 14-24° po koraku). Okret je prošao kroz pravac trema (prolaz sa strane međupodesta) -
     * tačka je izašla u trem ka Kuli, a srednji krak (ka severu) uzela za desni bočni krak naviše na P.
     * Korisnik: "Otišla na bočni kad sam išao centralnim", "tačka otišla na P umesto -1". Odredište je ispod - okret nije ulazak u trem.
     */
    @Test
    fun amfS1_downSideFlight_gradualTurnOnLanding_takesMiddleFlightDown() {
        val recorded = timedSteps(
            """
            155|0.28|-0.98|458.90 157|0.79|-0.24|460.04 155|0.79|-0.21|460.82 152|0.79|0.86|461.44 162|0.79|0.42|462.05
            168|0.79|0.87|462.64 166|0.79|0.96|463.25 163|0.79|0.62|463.91 158|0.79|0.93|464.53 158|0.79|0.47|465.17
            162|0.79|0.89|465.72 157|0.79|0.14|466.35 149|0.79|0.18|466.99 135|0.79|0.51|467.44 116|0.79|-0.24|467.97
            92|0.40|-0.38|468.39 62|0.27|-2.43|468.74 47|0.22|-0.89|469.11 21|0.79|-0.98|470.68 11|0.79|0.46|471.31
            359|0.79|0.30|471.90 358|0.79|0.37|472.60 356|0.79|-0.13|473.41 357|0.79|0.27|474.07 359|0.79|0.14|474.76
            0|0.79|0.22|475.52 358|0.79|0.25|476.15 354|0.79|0.55|476.75 355|0.79|0.24|477.35 358|0.79|0.62|478.08
            0|0.79|0.58|478.65 357|0.79|0.08|479.17 357|0.79|-0.30|479.69 12|0.79|-0.13|480.31 31|0.79|-0.14|480.82
            43|0.39|-0.18|481.38 44|0.79|-0.18|482.00 41|0.79|-0.74|482.66 33|0.79|-0.51|483.24 19|0.31|-1.10|483.81
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", 0), Offset(0.22465841f, 0.77822846f), measure = false)
            destination = PdrPlace("AMF", -1)
        }
        for (s in recorded) {
            locator.walk("AMF", s)
            if (s.timeS in 461.0..472.0) assertTrue("${s.timeS}: na stepeništu", locator.onStairs)
        }
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Teren 25.11.2026 (hod-20261125-153900, 1091-1106 s, Biblioteka -> NTP-117): odmah posle ulaska kompas ~50° pored kraka S2, pa je tačka
     * 10 koraka penjanja išla hodnikom pored stepeništa. Koraci su jasno stepenice, a odredište je na spratu -> na krak.
     */
    @Test
    fun ntpS2_compassOffAfterEntry_stairGait_destinationUpstairs_entersFlight() {
        val recorded = timedSteps(
            """
            328|0.75|-1.72|1091.05 325|0.65|-0.09|1091.72 350|0.75|-0.35|1092.40 20|0.45|-0.84|1093.08 51|0.56|-0.31|1093.38
            53|0.16|-1.03|1094.53 35|0.67|-1.49|1095.27 20|0.73|-0.67|1095.92 23|0.27|0.45|1096.45 31|0.75|-0.29|1096.71
            35|0.75|-0.51|1097.03 40|0.69|0.42|1097.60 40|0.75|0.22|1098.11 38|0.75|0.96|1098.66 36|0.75|1.03|1099.17
            36|0.75|0.82|1099.71 39|0.75|1.00|1100.25 40|0.75|1.17|1100.88 36|0.75|1.19|1101.49 39|0.75|0.61|1102.16
            55|0.75|0.99|1102.66 79|0.75|0.74|1103.42 103|0.75|0.51|1104.38
            """,
        )
        fun walked(destination: PdrPlace?): PdrLocator {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace("NTP", 0), Offset(0.5443938f, 0.8853775f), measure = false)
                this.destination = destination
            }
            recorded.forEach { locator.walk("NTP", it) }
            return locator
        }
        assertTrue("odredište na I spratu", walked(PdrPlace("NTP", 1)).onStairs)
        assertFalse("odredište u prizemlju", walked(PdrPlace("NTP", 0)).onStairs)
        assertFalse("bez odredišta", walked(null).onStairs)
    }

    /**
     * Teren 23.11.2026 (hod-20261123-160225, 157-183 s, 016 -> A1): uz krak NB prizemlja, popreko preko međupodesta, pa u stakleni
     * prolaz - tačka je čekala na međupodestu do "Ovde sam" na vratima prolaza. Okret ka podestu pa nazad na pravac kraka (drugi krak bi
     * bio okret od ~180°), a odredište je u AMF-u - u prolaz, bez 4 koraka pravo.
     */
    @Test
    fun nbLandingToGlassPassage_acrossAndBack_leavesStairsEarly() {
        val recorded = timedSteps(
            """
            87|0.82|0.59|157.10 90|0.82|0.70|157.64 90|0.64|0.92|158.25 90|0.54|0.06|158.80 94|0.82|0.01|159.46
            93|0.82|0.68|160.01 90|0.82|0.64|160.65 85|0.82|0.54|161.15 79|0.82|0.53|161.73 72|0.82|0.33|162.31
            69|0.82|0.73|162.92 68|0.82|0.05|163.51 67|0.82|-0.43|164.11 63|0.82|0.28|164.68 52|0.71|0.60|165.26
            40|0.82|-0.25|165.87 26|0.82|0.48|166.51 15|0.82|0.27|167.12 8|0.82|0.17|167.70 4|0.82|0.16|168.16
            359|0.82|0.17|168.62 352|0.82|0.69|169.22 351|0.82|0.28|169.86 352|0.82|1.35|170.44 354|0.82|1.26|171.05
            351|0.82|0.93|171.63 345|0.82|0.48|172.24 343|0.82|1.13|172.79 343|0.82|0.93|173.40 341|0.82|1.58|173.97
            337|0.82|0.74|174.62 343|0.30|1.40|175.29 21|0.82|-0.32|176.39 48|0.82|0.29|177.06 66|0.61|0.21|177.77
            57|0.82|0.03|178.41 35|0.82|-0.19|179.14 8|0.82|0.15|179.85 353|0.82|0.32|180.52 343|0.82|0.62|181.10
            340|0.82|0.62|181.70 339|0.82|0.38|182.30
            """,
        )
        fun walked(destination: PdrPlace?): PdrLocator {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace("NB", 0), Offset(0.24077053f, 0.4020976f), measure = false)
                this.destination = destination
            }
            assertTrue(recorded.mapNotNull { locator.walk("NB", it) }.isEmpty())
            return locator
        }
        val toAmf = walked(PdrPlace("AMF", 0))
        assertFalse("na vratima prolaza", toAmf.onStairs)
        assertEquals("NB-0-PROLAZ-AMF", toAmf.match!!.point.to.id)
        // Odredište na višem spratu NB-a: kao ranije (tek posle 4 koraka pravo).
        assertTrue(walked(PdrPlace("NB", 2)).onStairs)
    }

    /**
     * Teren 23.11.2026 (hod-20261123-160225, 539-546 s, F 006 -> A2): sa kraka F prizemlja desno na pasarelu (drugi krak je levo) - tačka
     * je 4 koraka išla podestom na suprotnu stranu, pa skočila na vrata pasarele ("kao da je bilo malo kašnjenje na prelazu sa stepenica
     * F-bloka u prolaz"). Okret na stranu pasarele i dva koraka ka njoj - na vratima.
     */
    @Test
    fun fFlightToPasarela_turnAwayFromSecondFlight_leavesStairsEarly() {
        val recorded = timedSteps(
            """
            78|0.82|0.42|539.13 78|0.82|0.97|539.74 82|0.82|0.80|540.36 81|0.82|1.58|540.88 79|0.82|1.16|541.50
            81|0.82|1.39|542.09 89|0.82|1.32|542.77 96|0.82|0.52|543.52 125|0.82|0.05|544.28 150|0.82|0.42|544.87
            167|0.82|0.05|545.48 173|0.82|0.33|546.08
            """,
        )
        val mark = Offset(0.7301811f, 0.7358861f)
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("F", 0), mark, measure = false, timeNs = 538_840_000_000L)
            destination = PdrPlace("AMF", 0)
        }
        for (step in recorded) {
            locator.walk("F", step)
            // Tačka ne ide podestom ka drugom kraku (na planu naviše od kraka).
            assertTrue("${step.timeS}: ${locator.raw!!.y}", locator.raw!!.y > 0.70f)
        }
        assertFalse(locator.onStairs)
        assertEquals("F-0-PROLAZ-AMF", locator.match!!.point.to.id)
    }

    /**
     * Teren 23.11.2026 (hod-20261123-160225, 484-538 s, F 006 -> A2): hodnikom F prizemlja (put 108 %), pa ukoso preko hola na krak ka
     * pasareli - tačka je hol već prošla i išla hodnikom uporedo sa krakom ("Ovde sam" na kraku, 7 m). Koraci su stepenice, pravcem
     * kraka, a odredište je u drugoj zgradi -> na krak. Bez odredišta, ili sa odredištem u prizemlju - hodnikom kao ranije.
     */
    @Test
    fun fGroundFloor_stairGaitBesideFlight_destinationElsewhere_entersFlight() {
        val recorded = timedSteps(
            """
            75|0.23|-1.20|484.25 83|0.30|-1.16|501.20 92|0.82|-0.51|501.97 93|0.77|-0.18|502.62 89|0.79|-0.85|503.33
            89|0.82|-0.37|503.98 86|0.82|-0.51|504.73 88|0.82|0.08|505.33 88|0.82|-0.15|506.06 89|0.82|-0.24|506.71
            90|0.74|-0.69|507.43 92|0.82|-0.34|508.03 93|0.82|-0.22|508.68 94|0.82|-0.21|509.29 89|0.82|-0.66|509.98
            90|0.82|-0.29|510.58 89|0.82|-0.23|511.27 82|0.82|0.07|511.95 77|0.74|0.06|512.57 77|0.44|-0.82|512.83
            84|0.82|-0.27|513.16 81|0.82|0.12|513.80 81|0.82|0.19|514.44 79|0.82|-0.25|515.11 79|0.82|0.03|515.73
            81|0.82|0.08|516.36 86|0.82|-0.08|516.95 92|0.82|0.14|517.63 97|0.19|-0.01|518.22 97|0.82|-0.70|518.88
            95|0.65|-0.22|519.52 86|0.25|-0.12|520.23 85|0.68|-0.04|520.87 86|0.82|-0.53|521.66 87|0.55|0.08|522.25
            89|0.82|-0.48|523.00 91|0.82|0.16|523.60 94|0.26|0.18|524.27 99|0.82|-0.00|524.95 102|0.71|-0.79|525.67
            109|0.82|0.06|526.26 116|0.74|-0.50|527.05 126|0.78|-0.13|527.66 136|0.49|-0.69|528.47 144|0.75|-0.33|529.17
            150|0.82|-0.24|529.97 151|0.40|0.21|530.62 145|0.82|-0.61|531.24 133|0.82|0.23|532.02 120|0.35|-0.28|532.66
            104|0.82|-0.26|533.33 94|0.82|0.34|534.19 89|0.82|0.68|534.96 84|0.82|0.49|535.78 82|0.82|1.04|536.53
            80|0.82|0.73|537.40 78|0.82|0.83|538.18
            """,
        )
        fun walked(destination: PdrPlace?): PdrLocator {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace("F", 0), Offset(0.1658587f, 0.4621717f), measure = false)
                this.destination = destination
            }
            recorded.forEach { locator.walk("F", it) }
            return locator
        }
        assertTrue("odredište u AMF-u", walked(PdrPlace("AMF", 0)).onStairs)
        assertTrue("odredište na I spratu", walked(PdrPlace("F", 1)).onStairs)
        assertFalse("odredište u prizemlju", walked(PdrPlace("F", 0)).onStairs)
        assertFalse("bez odredišta", walked(null).onStairs)
    }

    /**
     * Teren 12.11.2026 (F 010 -> Skriptarnica): na kraku naviše iz prizemlja F-a ruta je kretala od dna kraka naniže I sprata ("Niz
     * stepenice do podesta · pa desno u prolaz") - nemoguć put preko I sprata nazad na isti podest. Ta ruta se odbacuje.
     */
    @Test
    fun fGroundFloor_upFlightToPasarela_routeNotBackDownFromFirstFloor() {
        val locator = locatorAt("F-0-S").apply { destination = PdrPlace("AMF", -1) }
        // Krak naviše prizemlja ide ka pasareli (podest je na njegovom kraju).
        val flight = magneticAzimuth(graph.position(node("F-0-S")), graph.position(node("F-0-PROLAZ-AMF")))
        repeat(4) { locator.step(flight, stepM) }
        assertTrue(locator.onStairs)
        val starts = locator.routeStarts().map { it.id }
        assertEquals(listOf("F-1-S-D", "F-0-S"), starts)
        val target = checkNotNull(graph.room("Skriptarnica")).id
        val routes = starts.map { checkNotNull(graph.route(it, target)) }
        assertTrue(locator.backtracksToLanding(routes[0]))
        assertTrue(!locator.backtracksToLanding(routes[1]))
    }

    /**
     * Teren 02.11.2026 (hod-20261102-113329, 1160-1202 s, zadatak F 214 -> Amfiteatri): II -> I, pa niz krak sa I sprata na
     * međupodest i postepeno (~6° po koraku) udesno na pasarelu. Okret nikad nije prešao prag okreta (smer kraka ga je pratio),
     * pa je posle 10 koraka "prvi krak predug" tačka vraćena u hol I sprata; "Ovde sam" u Amfiteatrima. Ruta je za to vreme
     * kretala od vrha kraka (snimak ekrana: linija nazad uz krak pa dijagonalno do pasarele).
     */
    @Test
    fun fBlockFirstFloor_downFlightAndSlowTurnToPasarela_entersAmf() {
        val recorded = timedSteps(
            """
            120|0.29|-0.14|1160.51 118|0.78|-0.25|1161.54 114|0.78|0.55|1162.14 107|0.78|1.37|1162.74 99|0.78|1.01|1163.36
            95|0.78|0.66|1163.99 98|0.78|0.39|1164.60 102|0.78|0.98|1165.26 102|0.78|0.77|1165.85 106|0.78|1.18|1166.49
            115|0.78|0.65|1167.13 121|0.78|0.73|1167.77 125|0.78|1.16|1168.45 132|0.78|0.67|1168.96 146|0.78|0.58|1169.56
            176|0.61|-0.08|1170.15 207|0.63|-0.05|1170.41 234|0.78|-0.82|1170.86 248|0.78|-0.11|1171.58 267|0.78|0.04|1172.50
            282|0.78|0.94|1173.12 290|0.78|0.95|1173.71 287|0.78|0.59|1174.38 284|0.78|1.27|1174.95 285|0.78|1.05|1175.57
            293|0.78|1.10|1176.15 300|0.78|0.88|1176.80 304|0.78|0.93|1177.42 306|0.78|0.72|1178.14 307|0.78|0.44|1178.77
            309|0.78|0.81|1179.40 314|0.78|0.88|1180.11 322|0.78|1.23|1180.68 334|0.78|0.63|1181.28 2|0.78|-0.26|1181.99
            31|0.78|0.09|1182.68 61|0.78|-0.29|1183.46 82|0.26|-0.15|1184.08 99|0.78|0.03|1184.97 105|0.78|0.53|1185.70
            108|0.78|0.79|1186.33 111|0.78|0.71|1186.98 112|0.78|0.50|1187.71 112|0.76|-0.65|1187.97 110|0.78|0.70|1188.31
            112|0.78|0.07|1189.03 112|0.78|-0.09|1189.72 110|0.78|-0.11|1189.97 107|0.20|-0.58|1190.99 108|0.78|-0.47|1191.64
            115|0.78|0.17|1192.48 122|0.78|0.72|1193.16 127|0.78|0.87|1193.89 131|0.78|0.39|1194.48 138|0.78|0.74|1195.09
            148|0.78|0.60|1195.53 74|0.78|-0.71|1196.04 88|0.78|0.30|1196.64 101|0.78|0.38|1197.24 112|0.78|0.29|1197.86
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("F", 2), Offset(0.66107655f, 0.63102925f), measure = false)
            destination = PdrPlace("AMF", -1)
        }
        var startsAtPasarela = false
        val reasons = recorded.mapNotNull { s ->
            locator.walk(if (s.timeS >= 1196.0) "AMF" else "F", s).also {
                if (locator.place == PdrPlace("F", 1) && locator.routeStarts().any { it.id == "F-1-PROLAZ-AMF" }) startsAtPasarela = true
            }
        }
        assertEquals("$reasons", PlaceReason.STEPENICE, reasons.first())
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
        // Na kraju kraka (međupodest) ruta kreće od pasarele, ne od vrha kraka.
        assertTrue(startsAtPasarela)
    }

    /** Ivica samo za rutu niz krak do prolaza sa međupodesta se crta preko kraja kraka (F I sprat: pasarela je sa strane). */
    @Test
    fun flightBends_downFootToLandingPassage() {
        val bends = flightBends(graph, stairPaths)
        val bend = checkNotNull(bends["F-1-S-D" to "F-1-PROLAZ-AMF"])
        assertEquals(bend, bends["F-1-PROLAZ-AMF" to "F-1-S-D"])
        val foot = node("F-1-S-D")
        val gate = node("F-1-PROLAZ-AMF")
        // Kraj kraka je dalje od vrha kraka nego pasarela u pravcu kraka, i bliže pasareli nego vrh kraka.
        assertTrue(hypot(bend.x - gate.x, bend.y - gate.y) < hypot(foot.x - gate.x, foot.y - gate.y))
        assertTrue("NB-1-S-D" to "NB-1-PROLAZ-AMF" in bends)
        // Ostale ivice se ne savijaju.
        assertTrue(bends.keys.all { (a, b) -> "PROLAZ" in a || "PROLAZ" in b })
    }

    /**
     * Teren 02.11.2026 popodne (AMF P, ruta ka Biblioteci): linija rute se završavala na vrhu stepeništa i "nestajala" pri
     * silasku na međupodest. Ivica stepenica se crta krakom do međupodesta na oba sprata; oba dela se sastaju na istoj tački.
     */
    @Test
    fun stairLegs_routeLineAlongFlightsToLanding() {
        val legs = stairLegs(graph, stairPaths)
        // AMF S1: sa račvanja hodnika u prizemlju pod pravim uglom do bočnog kraka, niz njega na podest; na -1 srednjim krakom.
        val down = checkNotNull(legs["AMF-0-S1-D" to "AMF-m1-S1"])
        val up = checkNotNull(legs["AMF-m1-S1" to "AMF-0-S1-D"])
        val fork = node("AMF-0-S1-D")
        assertEquals(5, down.size)
        assertEquals(fork.y, down[0].y, 1e-4f)
        assertEquals(down[0].x, down[1].x, 1e-4f)
        assertEquals(down[2], up.last())
        // Teren 13.11.2026: sa P linija ide i preko podesta na vrh srednjeg kraka (gde na −1 počinje) i deo niz njega - ka −1.
        assertEquals(down[3], up.first())
        assertEquals(down[3].x, down[4].x, 1e-4f)
        assertTrue(down[4].y < down[3].y && down[4].y > node("AMF-m1-S1").y)
        // NTP S1, I -> II: krak naviše i međupodest na I, krak naniže na II do dna kraka (čvor S1-D je na kraju putanje), pa preko
        // međupodesta na drugi krak.
        val ntpUp = checkNotNull(legs["NTP-1-S1" to "NTP-2-S1-D"])
        val ntpDown = checkNotNull(legs["NTP-2-S1-D" to "NTP-1-S1"])
        assertEquals(2, ntpUp.size)
        assertEquals(3, ntpDown.size)
        assertEquals(ntpUp.last(), ntpDown.first())
        assertEquals(ntpUp.first(), ntpDown[1])
        // Samo ivice stepenica između spratova, i samo stepeništa sa krakovima (Kula je spirala).
        assertTrue(legs.keys.all { (a, b) -> graph.edge(a, b)?.type == EdgeType.STEPENICE && node(a).floor != node(b).floor })
        assertTrue(legs.keys.none { (a, _) -> a.startsWith("KULA") })
        assertTrue("NB-0-S" to "NB-1-S-D" in legs)
    }

    /**
     * Teren 09.11.2026 popodne (snimak ekrana 17:17, AMF P -> Skriptarnica): linija je uvek išla desnim bočnim krakom S1 (prva
     * varijanta), a korisnik je, malo levo od sredine hodnika, sišao levim - "treba sugerisati bliži krak". Varijante su iste na oba
     * sprata; pri silasku bira se krak bliži korisniku, a iz sredine hodnika (podjednako blizu) prvi, kao ranije.
     */
    @Test
    fun stairLegVariants_nearestSideFlightOfAmfS1() {
        val variants = stairLegVariants(graph, stairPaths)
        val down = checkNotNull(variants["AMF-0-S1-D" to "AMF-m1-S1"])
        val up = checkNotNull(variants["AMF-m1-S1" to "AMF-0-S1-D"])
        assertEquals(2, down.size)
        assertEquals(2, up.size)
        // Varijanta i se na oba sprata sastaje na istom mestu podesta, a desni i levi krak su na suprotnim stranama račvanja.
        for (i in 0..1) assertEquals(down[i][down[i].size - 3], up[i].last())
        val fork = node("AMF-0-S1-D")
        assertTrue((down[0][1].x - fork.x) * (down[1][1].x - fork.x) < 0f)
        assertEquals(stairLegs(graph, stairPaths)["AMF-0-S1-D" to "AMF-m1-S1"], down[0])
        // Plan u px (kao na ekranu): AMF viewport (30, −80) 820 x 310 px plana.
        val (w, h) = 820f to 310f
        val lines = down.map { leg -> leg.map { Offset(it.x * w, it.y * h) } }
        fun at(x: Float, y: Float) = Offset(x - 30f, y + 80f)
        val leftIndex = if (down[0][1].x < fork.x) 0 else 1
        // Slobodna pozicija 0,8 m levo od sredine, 2 m pred račvanjem (replay 371 s): levi krak.
        assertEquals(leftIndex, nearestLegVariant(lines, at(242f, 123f), 0.01f, w))
        assertEquals(1 - leftIndex, nearestLegVariant(lines, at(262f, 123f), 0.01f, w))
        // Sredina hodnika (čvor H250_101) i bez tačke: prva varijanta.
        assertEquals(0, nearestLegVariant(lines, node("AMF-0-H250_101").let { Offset(it.x * w, it.y * h) }, 0.01f, w))
        assertEquals(0, nearestLegVariant(lines, null, 0.01f, w))
        // Traka ka bočnim vratima Čitaonice (desni krak): desni.
        assertEquals(1 - leftIndex, nearestLegVariant(lines, node("AMF-0-S1-D-DESNO").let { Offset(it.x * w, it.y * h) }, 0.01f, w))
    }

    /**
     * Teren 03.11.2026 (snimak ekrana, AMF P ka Skriptarnici): tačka na traci ka desnom bočnom kraku S1 (čvor S1-D-DESNO), a ruta
     * počinje na račvanju S1-D - linija od tačke dalje niz krak, ne nazad do račvanja pa pod pravim uglom opet preko tačke.
     */
    @Test
    fun legFromPosition_onSideFlightLane_startsAtPosition() {
        val legs = stairLegs(graph, stairPaths)
        val fork = node("AMF-0-S1-D").let { Offset(it.x, it.y) }
        val leg = checkNotNull(legs["AMF-0-S1-D" to "AMF-m1-S1"]).map { Offset(it.x, it.y) }
        val lane = node("AMF-0-S1-D-DESNO").let { Offset(it.x, it.y) }
        val ahead = checkNotNull(legFromPosition(lane, fork, leg))
        assertEquals(lane.x, ahead.first().x, 1e-4f)
        assertEquals(lane.y, ahead.first().y, 1e-4f)
        assertEquals(leg.last(), ahead.last())
        assertTrue("bez povratka na račvanje", ahead.none { (it - fork).getDistance() < 1e-4f })
        // Iz hodnika ispred račvanja linija ide kroz čvor kao ranije.
        val hall = node("AMF-0-H250_50").let { Offset(it.x, it.y) }
        assertNull(legFromPosition(hall, fork, leg))
    }

    /**
     * Teren 30.11.2026 (NB IV -> Scen-LAB, snimci ekrana na III, II i I): pri silasku ruta kreće od dna kraka kojim se stiglo (NB-3-S),
     * a linija je od njega išla uz krak naviše ovog sprata - deo linije niz drugi krak (sledeći sprat) leži na planu preko njega. Sada
     * linija ide preko podesta sprata do kraka naniže, a tačka na podestu (između dva dna) ne vuče liniju nazad. U px plana NB (crta se
     * u px platna iste razmere, relativne koordinate nisu iste razmere po x i y).
     */
    @Test
    fun legAhead_nbDescentAcrossFloorLanding_notUpTheArrivalFlight() {
        fun px(x: Float, y: Float) = Offset(x * 750f, y * 275f)
        val foot = node("NB-3-S").let { px(it.x, it.y) }
        val downFoot = node("NB-3-S-D").let { px(it.x, it.y) }
        val leg = checkNotNull(stairLegs(graph, stairPaths)["NB-3-S-D" to "NB-2-S"]).map { px(it.x, it.y) }
        // Ranije: od dna kraka naviše "napred" niz deo linije na sledećem kraku - uz krak naviše.
        assertNotNull(legFromPosition(foot, downFoot, leg))
        assertNull(legAhead(foot, downFoot, leg, down = true))
        // Na podestu sprata između dva dna: prvi čvor je iza; na kraku ili na samom čvoru nije.
        assertTrue(startsBehind(Offset((foot.x + downFoot.x) / 2, foot.y), foot, downFoot, 1f))
        assertFalse(startsBehind(foot + Offset(0f, -20f), foot, downFoot, 1f))
        assertFalse(startsBehind(foot, foot, downFoot, 1f))
        // AMF S1 (traka ka bočnom kraku, naniže) kao ranije.
        val fork = node("AMF-0-S1-D").let { Offset(it.x, it.y) }
        val amfLeg = checkNotNull(stairLegs(graph, stairPaths)["AMF-0-S1-D" to "AMF-m1-S1"]).map { Offset(it.x, it.y) }
        val lane = node("AMF-0-S1-D-DESNO").let { Offset(it.x, it.y) }
        assertEquals(legFromPosition(lane, fork, amfLeg), legAhead(lane, fork, amfLeg, down = true))
    }

    /**
     * Teren 03.11.2026 popodne (snimak ekrana 16:27, Biblioteka -> Čitaonica): tačka na vrhu desnog bočnog kraka S1, ruta kreće od
     * račvanja S1-D, a sledeći čvor (S1-D-DESNO, ka bočnim vratima Čitaonice) je na traci između - linija od tačke trakom do njega.
     */
    @Test
    fun legBackTo_sideFlightTop_toDoorCorridorNodeOnLane() {
        val legs = stairLegs(graph, stairPaths)
        val fork = node("AMF-0-S1-D").let { Offset(it.x, it.y) }
        val leg = checkNotNull(legs["AMF-0-S1-D" to "AMF-m1-S1"]).map { Offset(it.x, it.y) }
        val top = node("AMF-0-S1-D-KRAK").let { Offset(it.x, it.y) }
        val lane = node("AMF-0-S1-D-VRATA").let { Offset(it.x, it.y) }
        val back = checkNotNull(legBackTo(top, fork, leg, lane, tolerance = 1e-3f))
        assertEquals(top.x, back.first().x, 1e-4f)
        assertEquals(top.y, back.first().y, 1e-4f)
        assertEquals(lane, back.last())
        assertTrue("bez račvanja", back.none { (it - fork).getDistance() < 1e-4f })
        // Vrata nisu na traci (u zidu Čitaonice, 1 m u stranu) - kao ranije.
        val door = node("AMF-0-V287_154").let { Offset(it.x, it.y) }
        assertNull(legBackTo(top, fork, leg, door, tolerance = 1e-3f))
        // Iz hodnika ispred račvanja - kao ranije.
        assertNull(legBackTo(node("AMF-0-H250_50").let { Offset(it.x, it.y) }, fork, leg, lane, tolerance = 1e-3f))
        // Sledeći čvor iza tačke (tačka je između račvanja i njega) - kao ranije.
        assertNull(legBackTo(lane, fork, leg, top, tolerance = 1e-3f))
    }

    /** Teren 07.11.2026 (snimak ekrana, bočna vrata Čitaonice): "voleo bih da bude upravna na vrata, a ne kosa". */
    @Test
    fun roomDoorCorner_perpendicularToWall() {
        val center = Offset(344.5f, 107f)
        // Zid uspravan (hodnik levo od vrata): vodoravno do sredine, pa uspravno.
        assertEquals(Offset(344.5f, 154f), roomDoorCorner(center, Offset(287f, 154f), Offset(277f, 154f)))
        // Zid vodoravan (hodnik ispod vrata): uspravno do sredine, pa vodoravno.
        assertEquals(Offset(300f, 107f), roomDoorCorner(center, Offset(300f, 207f), Offset(300f, 217f)))
        // Vrata naspram sredine - pravo.
        assertNull(roomDoorCorner(center, Offset(287f, 107f), Offset(277f, 107f)))
    }

    /**
     * Teren 07.11.2026 (AMF -1): stajao kod vrata Biblioteke, 2 m od dna srednjeg kraka S1; sitni koraci premeštanja telefona (vrh 0,7-1,1)
     * odneli su tačku na krak - "tačka je prešla na stepenice već dok sam stajao". Sitni koraci ne ulaze; prvi pravi korak ulazi.
     */
    @Test
    fun amfMinusOne_weakStepsAtFootOfFlight_noEntry_realStepEnters() {
        val locator = locatorAt("AMF-m1-H257_154")
        val foot = graph.position(node("AMF-m1-S1"))
        val azimuth = magneticAzimuth(graph.position(node("AMF-m1-H257_154")), foot)
        var t = 0L
        repeat(12) {
            t += 500_000_000L
            locator.step(azimuth, 0.4f, timeNs = t, peak = 0.8f)
            assertFalse("korak $it", locator.onStairs)
        }
        assertTrue("ostaje pred krakom: ${distance(locator.position(), foot)} m", distance(locator.position(), foot) < 1.5)
        t += 500_000_000L
        locator.step(azimuth, stepM, timeNs = t, peak = 2.4f)
        assertTrue(locator.onStairs)
    }

    /**
     * Teren 07.11.2026 (hod-20261107-123321, 1308-1345 s, smer kakav je imao telefon): izlazak kroz glavni ulaz NTP-a, "nije se desio
     * izlazak iz zgrade". Smer ~6° pored hodnika ostavio je slobodnu poziciju ~2 m u stranu, a poslednja ivica pred vratima je kosa - duž
     * nje nije "prošao vrata", pa je tačka skliznula na hodnik BB. Prolazak se meri i duž ose plana (upravno na zid).
     */
    @Test
    fun ntpMainEntrance_exitWithHeadingOffCorridor_thenTurnAlongWall() {
        val recorded = timedSteps(
            """
            157|0.78|0.29|1308.91 159|0.78|0.59|1309.53 161|0.78|0.84|1310.15 166|0.78|0.75|1310.76 171|0.78|0.69|1311.35 172|0.78|0.42|1311.99 173|0.78|0.97|1312.50
            173|0.78|0.41|1313.18 172|0.78|0.80|1313.72 169|0.78|0.52|1314.35 168|0.78|0.95|1314.97 170|0.78|0.66|1315.56 171|0.78|0.65|1316.13 176|0.78|0.16|1316.71
            180|0.78|0.50|1317.27 179|0.78|0.59|1317.84 180|0.78|0.53|1318.46 179|0.78|0.60|1319.04 177|0.78|0.33|1319.62 177|0.78|0.39|1320.23 178|0.78|0.40|1320.81
            178|0.78|0.25|1321.47 178|0.78|0.56|1322.05 177|0.78|0.78|1322.65 174|0.78|0.49|1323.28 174|0.78|0.36|1323.92 174|0.78|0.98|1324.50 178|0.78|-0.27|1325.25
            189|0.78|-0.84|1326.49 195|0.78|-0.46|1327.21 179|0.71|-0.70|1327.91 146|0.78|-0.08|1328.60 118|0.78|-0.39|1329.20 100|0.78|-0.46|1329.90 90|0.78|0.15|1330.59
            84|0.78|-0.25|1331.22 90|0.29|0.55|1331.79 93|0.71|0.12|1332.56 90|0.78|0.37|1333.24 96|0.78|0.36|1333.97 97|0.78|0.22|1334.55 93|0.78|-0.33|1335.30
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("NTP", 0), Offset(0.5330179f, 0.6776241f), measure = false)
        val reasons = recorded.mapNotNull { locator.walk("NTP", it) }
        assertTrue("$reasons na ${locator.place}", locator.place.isCampus)
    }

    /**
     * Teren 08.11.2026 (hod-20261108-100633, 2444-2464 s): opet glavni ulaz NTP-a - "izađem dva koraka pre tačke, skrenemo, i onda zato
     * tačka nikad ne izađe". Tačka je bila ~1,5 m iza korisnika (na čvoru hodnika pred vratima), slobodna pozicija ~2,5 m u stranu, a
     * posle izlaska skretanje uz zid - iza linije zida samo 0,5 m. Izlazak kroz spoljna vrata kad je slobodna pozicija iza zida.
     */
    @Test
    fun ntpMainEntrance_pointLagsBehind_exitThenTurnAlongWall() {
        val recorded = timedSteps(
            """
            162|0.64|-0.58|2444.16 160|0.79|-0.14|2444.95 154|0.79|0.34|2445.54 148|0.79|0.01|2446.18 142|0.79|0.56|2446.79 137|0.79|0.58|2447.36 128|0.79|0.35|2447.99
            131|0.79|-0.19|2448.50 139|0.74|0.30|2449.10 139|0.79|0.90|2449.67 138|0.79|0.48|2450.26 138|0.79|0.91|2450.84 140|0.79|0.70|2451.40 140|0.79|0.79|2451.96
            140|0.79|0.51|2452.51 142|0.79|0.81|2453.08 142|0.79|0.35|2453.67 144|0.79|0.89|2454.25 147|0.64|0.26|2454.82 174|0.50|-0.75|2455.78 185|0.26|-0.34|2456.05
            184|0.79|-0.75|2456.50 180|0.79|-0.58|2456.76 178|0.79|-0.71|2457.57 164|0.79|-0.56|2458.35 129|0.79|-0.09|2459.02 108|0.79|0.20|2459.73 100|0.65|0.28|2460.31
            89|0.38|-0.03|2460.88 74|0.79|0.66|2461.14 58|0.62|0.33|2461.66 55|0.79|-0.07|2462.36 58|0.79|-0.11|2463.13 55|0.24|-0.19|2463.86 65|0.52|-0.26|2464.34
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("NTP", 0), Offset(0.5393934f, 0.7758351f), measure = false)
        val reasons = recorded.mapNotNull { locator.walk("NTP", it) }
        assertTrue("$reasons na ${locator.place}", locator.place.isCampus)
    }

    /**
     * Teren 26.11.2026 (hod-20261126-155549, 993-1018 s): izlazak iz MI kroz glavni ulaz - tačka je stala na ulazu, a korisnik je izašao
     * ~12 m i tu stajao 30 s (GPS tačnosti 3 m; GPS izlazak traži 15 m od zida). "Zaglavila se tačka, neće da izađe". Čvor hodnika je bio
     * na istom mestu kao čvor ulaza (ivica dužine 0), pa izlazak kroz spoljna vrata nije imao pravac kroz zid.
     */
    @Test
    fun miMainEntrance_walkOut_leavesBuilding() {
        val recorded = timedSteps(
            """
            147|0.82|-0.61|993.50 162|0.82|-0.42|994.11 163|0.82|-0.28|994.62 162|0.82|0.08|995.24 157|0.82|-0.27|995.85
            162|0.32|0.01|996.41 166|0.82|-0.26|996.97 156|0.82|-0.04|997.54 160|0.42|-1.22|998.00 176|0.82|-1.10|998.26
            143|0.82|-0.43|998.94 122|0.19|-1.39|999.59 127|0.82|-0.75|1000.16 137|0.82|-0.17|1000.73 135|0.46|-0.28|1001.30
            149|0.82|-0.59|1001.89 160|0.82|0.19|1002.44 167|0.82|0.22|1003.06 172|0.82|-0.02|1003.82 181|0.82|0.29|1004.31
            180|0.82|0.36|1004.88 175|0.82|0.45|1005.46 169|0.82|-0.24|1006.13 174|0.82|-0.15|1006.77 176|0.82|-0.59|1007.40
            173|0.70|-0.40|1008.07 172|0.82|-0.76|1008.67 172|0.82|-0.17|1009.34 180|0.82|-0.11|1009.99 195|0.82|0.17|1010.55
            190|0.82|-0.23|1011.16 195|0.82|0.37|1011.79 208|0.81|-0.32|1012.57
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("MI", 0), Offset(0.47034f, 0.80308f), measure = false)
        val reasons = recorded.mapNotNull { locator.walk("MI", it) }
        assertTrue("$reasons na ${locator.place}", locator.place.isCampus)
    }

    /**
     * Teren 27.11.2026 (hod-20261127-100726, 785-792 s, mi-out "malo je duže trebalo da tačka izađe"): "Ovde sam" u hodniku predvorja (x 394),
     * pa pravo niz hodnik i kroz predvorje napolje (155-187°). Ulaz je bio na OSM tački (434, -508), 2,9 m u stranu, pa je put do vrata skretao
     * za 90° na (405, -540) - tačka je tu stajala 15 s, izašla tek po GPS-u (807 s). Sada je ulaz pravo ispred hodnika (vrata sa
     * evakuacionog plana).
     */
    @Test
    fun miMainEntrance_straightDownTheLobbyCorridor_leavesBuilding() {
        val recorded = timedSteps(
            """
            187|0.82|-0.46|785.26 177|0.82|-0.63|785.88 171|0.82|-0.38|786.56 168|0.60|-0.80|787.23 160|0.82|-0.82|787.69
            150|0.39|-0.90|788.17 157|0.76|-1.54|788.47 166|0.82|-0.11|788.96 159|0.82|-0.01|789.61 165|0.82|0.10|790.20
            171|0.82|-0.10|790.77 170|0.82|-0.10|791.34 164|0.82|-0.02|791.94 154|0.37|-0.09|792.48 160|0.82|-|793.10
            160|0.82|-|793.55
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("MI", 0), Offset(0.46102f, 0.83077f), measure = false)
        val reasons = recorded.mapNotNull { locator.walk("MI", it) }
        assertTrue("$reasons na ${locator.place}", locator.place.isCampus)
    }

    /**
     * Teren 08.11.2026 (hod-20261108-100633, 372-396 s, A1 -> F 319): pasarelom na međupodest, 3 koraka pravo pa okret ulevo ka kraku
     * kroz 4 koraka (319, 307, 288, 270°; krak ~260°). Smer kraka je bio uzet usred okreta (307°), pa je nastavak okreta na kraku
     * uzet za okret na podestu sprata - tačka je na I izašla sa stepeništa dok se korisnik penjao dalje ka II (ručno je označio II).
     */
    @Test
    fun fBlock_fromPasarela_turnOntoFlightContinues_staysOnStairsPastFirstFloor() {
        val recorded = timedSteps(
            """
            338|0.79|0.34|372.28 342|0.79|0.15|372.91 341|0.79|0.25|373.53 335|0.79|-0.14|374.10 319|0.79|-0.36|374.75 307|0.79|-0.72|375.44 288|0.79|-0.54|376.18
            270|0.79|0.31|376.92 262|0.79|0.22|377.59 267|0.79|0.68|378.24 270|0.79|0.56|378.88 271|0.79|0.78|379.48 271|0.79|1.01|380.09 265|0.79|0.48|380.74
            258|0.79|0.39|381.37 254|0.79|0.88|381.96 253|0.79|0.67|382.63 251|0.79|0.81|383.27 244|0.79|-0.31|384.38 224|0.79|-1.53|384.99 170|0.79|-0.10|385.62
            136|0.79|-1.00|386.22 108|0.79|-0.41|387.03 83|0.79|0.58|387.56 69|0.79|-0.07|388.27 65|0.79|0.95|388.91 67|0.79|0.68|389.53 73|0.79|0.35|390.19
            """,
        )
        val locator = locatorAt(inner("AMF-0-PROLAZ-F").id).apply { destination = PdrPlace("F", 3) }
        locator.walk("AMF-0-PROLAZ-F")
        val azimuth = magneticAzimuth(graph.position(inner("AMF-0-PROLAZ-F")), graph.position(node("AMF-0-PROLAZ-F")))
        var passed = 0
        while (!locator.onStairs) {
            locator.step(azimuth, stepM)
            check(++passed < 60) { "nije prešao pasarelu" }
        }
        val leftAt = recorded.firstOrNull { locator.walk("F", it); !locator.onStairs }?.timeS
        assertNull("sišao sa stepeništa u $leftAt s", leftAt)
        assertEquals(PdrPlace("F", 1), locator.place)
    }

    /**
     * Teren 08.11.2026 (hod-20261108-100633, 1125-1155 s, F 010 -> Skriptarnica): iz prizemlja F-a krakom naviše na međupodest, pa desno
     * na pasarelu. Pasarela je u grafu prizemlja vezana pravo za hodnik (ravnim hodom iz hodnika - replay 04.10.), pa sa podesta nije bilo
     * prolaza: posle 8 koraka "pravo" tačka je vraćena na dno kraka i tamo stajala ("Zaglavila se tačka na stepeništu, podestu F-bloka").
     */
    @Test
    fun fBlockGround_upFlightThenRightOntoPasarela_entersAmf() {
        val recorded = timedSteps(
            """
            104|0.23|-0.82|1125.94 104|0.58|-0.31|1126.92 109|0.21|-0.20|1127.79 119|0.79|-0.10|1128.48 127|0.79|0.18|1129.20 135|0.79|0.25|1129.82 136|0.79|0.10|1130.50
            134|0.79|-0.12|1131.21 128|0.79|0.37|1131.92 120|0.79|0.05|1132.59 103|0.79|0.66|1133.38 90|0.56|0.10|1134.31 83|0.79|0.28|1134.59 74|0.79|0.45|1135.36
            75|0.79|1.54|1136.05 67|0.79|0.59|1136.83 64|0.79|1.12|1137.52 71|0.79|0.79|1138.20 78|0.79|0.74|1138.94 80|0.79|1.00|1139.68 78|0.79|1.24|1140.37
            77|0.79|1.04|1141.13 79|0.79|0.76|1141.81 86|0.37|0.98|1142.45 94|0.79|0.72|1143.60 104|0.79|0.56|1144.48 126|0.56|0.37|1145.14 155|0.78|0.46|1145.89
            163|0.50|0.21|1146.24 176|0.23|-0.11|1146.50 176|0.79|0.17|1147.13 176|0.57|0.21|1147.78 173|0.79|0.38|1148.52 171|0.79|0.52|1149.09 170|0.79|0.49|1149.82
            81|0.79|0.59|1150.36 82|0.79|0.80|1150.97 84|0.79|0.36|1151.66 87|0.61|0.34|1152.31 90|0.79|-0.05|1152.98 89|0.79|0.44|1153.67 87|0.79|-0.01|1154.28
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("F", 0), Offset(0.57154876f, 0.49722716f), measure = false)
            destination = PdrPlace("AMF", -1)
        }
        // Od 1150,3 s su koraci na snimku već u Amfiteatrima (pravac u ravni plana AMF-a; F je zakrenut za 90°).
        val reasons = recorded.mapNotNull { locator.walk(if (it.timeS >= 1150.3) "AMF" else "F", it) }
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 08.11.2026 (hod-20261108-100633, 1774-1801 s, bez odredišta): iz prizemlja Kule kroz trem na podest S1, pa srednjim krakom na −1
     * (i dalje kroz glavni ulaz napolje). Bez odredišta prolaz bira nivo najbliži spratu sa koga se dolazi (AMF 0), pa je tačka otišla bočnim
     * krakom u prizemlje - "prešla je na P u AMF, a odatle ne može da izađe iz AMF". Prvi koraci posle trema jasno liče na silazak -> −1.
     */
    @Test
    fun kulaToAmf_throughPorchWithoutDestination_descentGaitTakesMiddleFlightDown() {
        val recorded = timedSteps(
            """
            25|0.28|-0.99|1774.44 26|0.37|0.35|1774.70 23|0.69|-0.33|1775.32 12|0.79|0.34|1776.09 3|0.79|0.65|1776.69 360|0.79|0.79|1777.26 1|0.79|0.96|1777.87
            4|0.79|1.13|1778.43 6|0.79|0.78|1779.05 11|0.79|1.13|1779.58 8|0.79|0.53|1780.18 6|0.79|1.14|1780.75 8|0.79|0.55|1781.36 12|0.79|0.87|1781.94
            21|0.79|0.68|1782.54 23|0.79|0.79|1783.07 23|0.79|0.53|1783.70 26|0.79|0.53|1784.36 29|0.79|0.73|1784.87 27|0.68|0.17|1785.48 24|0.79|0.45|1786.07
            23|0.79|0.23|1786.64 8|0.79|0.44|1787.29 2|0.79|0.91|1787.85 360|0.79|0.60|1788.47 2|0.79|1.01|1789.03 0|0.79|-0.18|1789.67 350|0.79|0.18|1790.46
            340|0.79|0.90|1791.02 335|0.79|0.84|1791.67 333|0.79|0.89|1792.26 332|0.79|0.94|1792.89 336|0.69|0.78|1793.44 352|0.79|0.27|1794.12 4|0.29|0.24|1794.71
            15|0.79|0.73|1795.36 15|0.29|1.03|1795.94 11|0.79|0.29|1796.61 10|0.79|0.50|1797.37 6|0.79|-0.34|1798.03 3|0.79|0.96|1798.55 1|0.79|-0.40|1798.91
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("KULA", 0), Offset(0.38076922f, 0.32419196f), measure = false)
        // Od 1781,9 s su koraci na snimku u ravni plana AMF-a.
        val reasons = recorded.mapNotNull { locator.walk(if (it.timeS >= 1781.9) "AMF" else "KULA", it) }
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons)
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Teren 09.11.2026 (hod-20261109-113244, 183-260 s, k-ii): "Ovde sam" na dnu spirale Kule na I, spiralom na II, par koraka u
     * hodnik (silazak sa spirale), ~23 s stajanja kod stepeništa, pa nazad niz spiralu na I. Ulazak je bio blokiran (tek sišao sa
     * spirale na ovom spratu), a okret niz spiralu kompas je izmerio samo ~267° - tačka je hodnikom oko jezgra ostala na II.
     */
    @Test
    fun kulaSpiral_standingOnUpperFloor_thenBackDown_reachesFloorBelow() {
        val recorded = timedSteps(
            """
            16|0.82|-0.51|184.41 7|0.82|1.31|185.09 5|0.82|0.93|185.80 26|0.82|0.44|186.68 50|0.82|0.09|187.29 71|0.82|0.68|187.94 80|0.82|1.56|188.50
            86|0.82|0.75|189.17 88|0.82|0.90|189.82 94|0.82|1.32|190.60 108|0.82|0.53|191.45 126|0.82|0.35|192.25 139|0.82|0.44|192.51 176|0.49|0.70|193.08
            215|0.82|-0.17|194.19 233|0.82|0.37|194.85 243|0.50|0.16|195.61 242|0.41|0.69|196.40 242|0.82|0.53|197.38 246|0.82|1.11|198.08 260|0.82|0.78|199.05
            268|0.51|0.98|199.81 273|0.82|-0.30|200.07 269|0.82|0.04|200.84 267|0.82|0.03|201.50 257|0.82|0.24|202.20 251|0.79|-0.05|203.05 241|0.28|-0.21|204.08
            226|0.70|-0.38|204.48 68|0.22|-1.11|214.36 58|0.82|-0.54|215.11 61|0.19|-0.06|216.10 64|0.58|-0.80|217.48 74|0.82|-0.16|240.61 78|0.29|0.05|241.30
            82|0.34|-0.55|242.22 81|0.18|-0.98|242.52 75|0.82|0.48|243.10 75|0.59|0.71|243.71 76|0.82|0.75|244.48 76|0.82|1.05|245.16 74|0.82|1.28|245.87
            70|0.82|1.02|246.62 62|0.82|0.95|247.22 44|0.82|0.78|247.90 13|0.82|0.21|248.60 351|0.82|0.74|249.32 334|0.82|0.91|250.08 318|0.64|0.64|250.64
            281|0.82|0.02|251.64 265|0.82|0.68|252.34 256|0.82|1.30|252.99 253|0.82|1.29|253.64 252|0.82|1.38|254.27 250|0.82|1.10|254.95 239|0.82|0.40|255.68
            227|0.82|0.88|256.25 205|0.82|0.60|257.23 190|0.82|0.80|258.01 182|0.82|0.58|258.83 168|0.33|0.41|259.55
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("KULA", 1), Offset(0.53223854f, 0.5727814f), measure = false)
        val log = ArrayList<String>()
        var now = 0.0
        locator.trace = { log += "$now $it" }
        val floors = recorded.map { now = it.timeS; locator.walk("KULA", it); it.timeS to locator.place.floor }
        assertTrue("$floors", floors.any { it.second == 2 })
        assertEquals("$log", PdrPlace("KULA", 1), locator.place)
    }

    /**
     * Isti snimak, 269-290 s (koraci iz ponovo puštenog detektora): "Ovde sam" na dnu spirale na I, pa niz spiralu u prizemlje. Prvi
     * korak (31°, prilaz) je bliži kraku naviše (0°) nego naniže (90°), pa je ulazak bio naviše; skretanje ka kraku naniže (76-81°, znak
     * 1,0-1,7) je stiglo uz drugo gazište (posle pravila "prerano skretanje"), pa je okret suprotno od kazaljke bio "okret nazad" i tačka
     * je hodnikom otišla u prolaz ka NB-u.
     */
    @Test
    fun kulaSpiral_firstStepTowardUpFlight_butDescending_reachesGroundFloor() {
        val recorded = timedSteps(
            """
            31|0.29|-0.34|269.73 34|0.27|-0.75|270.51 52|0.32|-0.80|271.38 67|0.82|0.34|272.14 76|0.82|1.05|272.81 81|0.82|1.68|273.39 81|0.82|1.37|274.07
            79|0.82|1.42|274.68 71|0.82|1.56|275.42 60|0.82|1.06|276.10 50|0.82|0.85|276.61 17|0.82|0.38|277.63 355|0.82|0.85|278.17 318|0.82|1.50|278.81
            300|0.82|0.94|279.26 274|0.82|0.35|280.09 264|0.82|1.09|280.80 254|0.82|1.42|281.43 247|0.82|0.85|282.07 239|0.82|1.21|282.78 229|0.82|1.49|283.39
            215|0.82|1.79|284.02 202|0.82|1.04|284.77 200|0.82|1.52|285.40 208|0.82|1.25|286.01 222|0.21|1.10|286.54
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("KULA", 1), Offset(0.5315065f, 0.55588645f), measure = false)
        val log = ArrayList<String>()
        var now = 0.0
        locator.trace = { log += "$now $it" }
        recorded.forEach { now = it.timeS; locator.walk("KULA", it) }
        assertEquals("$log", PdrPlace("KULA", 0), locator.place)
        // Bez ponavljanja kruga naniže tačka ostaje na I (okret nazad -> hodnik).
        assertTrue("$log", log.any { "liči na silazak" in it })
    }

    /**
     * Teren 09.11.2026 (hod-20261109-113244, 288-326 s, k-trem-up, koraci iz ponovo puštenog detektora): iz prizemlja Kule kroz trem na
     * podest S1 bez odredišta, preko podesta pa levim bočnim krakom NAVIŠE u prizemlje AMF-a ("Ovde sam" u 326 s u prizemlju). Znak
     * penjanja je od 6. koraka posle trema visok (medijana 0,82 na 8. koraku) - pravilo silaska posle trema je tačku slalo na −1.
     */
    @Test
    fun kulaToAmf_throughPorchWithoutDestination_sideFlightUp_staysOnGroundFloor() {
        val recorded = timedSteps(
            """
            312|0.82|0.69|291.96 312|0.82|0.78|292.72 318|0.82|0.44|293.23 330|0.82|0.79|293.87 338|0.82|0.61|294.47 345|0.82|0.58|295.11 341|0.82|0.48|295.72 336|0.82|0.98|296.41
            329|0.82|0.77|296.95 342|0.82|1.12|297.51 342|0.82|0.42|298.09 343|0.82|0.66|298.66 345|0.82|0.72|299.21 345|0.82|0.34|299.77 347|0.82|1.17|300.33
            347|0.82|0.52|300.96 345|0.82|0.37|301.47 348|0.82|0.43|302.00 352|0.82|0.85|302.62 348|0.82|0.45|303.14 344|0.82|0.45|303.78 348|0.82|0.25|304.36
            356|0.82|0.15|304.91 357|0.82|0.27|305.48 357|0.82|0.05|306.03 348|0.82|-0.73|306.28 334|0.82|0.78|306.64 331|0.82|0.50|307.23 332|0.82|0.34|307.79
            328|0.82|0.18|308.38 325|0.82|0.63|308.94 323|0.82|0.11|309.61 325|0.82|-0.08|310.27 336|0.82|0.21|310.87 341|0.82|0.59|311.45 339|0.82|1.24|312.06
            334|0.82|0.82|312.69 335|0.82|0.69|313.44 336|0.82|0.91|314.18 337|0.82|0.99|314.89 338|0.82|0.65|315.56 335|0.82|1.30|316.19 332|0.82|0.68|316.83
            331|0.82|0.48|317.66 339|0.82|0.22|318.60 351|0.62|0.14|319.21 8|0.82|-0.43|319.95 8|0.82|0.20|320.59 0|0.82|-0.18|321.27 352|0.82|-0.11|321.92
            """,
        )
        // Hodnik prizemlja Kule ka holu trema (274, 429 px plana): prolaz počinje u 297,5 s kao u replay-u.
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        locator.setPosition(PdrPlace("KULA", 0), Offset(0.47857143f, 0.4691f), measure = false)
        val log = ArrayList<String>()
        var now = 0.0
        locator.trace = { log += "$now $it" }
        // Od 302 s su koraci na snimku u ravni plana AMF-a.
        val reasons = recorded.mapNotNull { now = it.timeS; locator.walk(if (it.timeS >= 302.0) "AMF" else "KULA", it) }
        assertTrue("$reasons $log", PlaceReason.PROLAZ in reasons)
        assertEquals("$log", PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 09.11.2026 popodne (hod-20261109-171101, 510-550 s, k-trem): iz hola Kule kroz trem bez odredišta, pa pravo niz srednji krak
     * S1 na −1 i hodnikom −1 ka severu. Znak stepenica je bio slab, pa je tačka otišla bočnim krakom u prizemlje ("bode oči"); nivo se
     * po senzorima ne razlikuje - pitanje "gore ili dole?" ([LevelPrompt]).
     */
    private val porchDownSteps = timedSteps(
        """
        354|0.19|-0.79|510.69 328|0.27|-1.14|510.94 348|0.35|-1.04|512.40 343|0.35|-1.07|522.38 343|0.48|-0.67|523.23 347|0.35|-0.94|524.03 345|0.81|-0.76|524.83
        343|0.81|0.06|525.59 344|0.81|-0.06|526.25 347|0.81|0.18|526.99 350|0.81|-0.41|527.25 355|0.81|-0.96|527.61 354|0.81|0.23|528.21 348|0.81|0.09|528.79
        345|0.81|0.20|529.37 346|0.81|0.36|529.96 347|0.81|0.59|530.51 347|0.81|0.29|531.09 350|0.81|0.54|531.65 352|0.81|0.30|532.22 352|0.81|0.33|532.77
        356|0.81|0.03|533.36 359|0.81|0.02|533.97 358|0.81|0.46|534.49 354|0.81|0.04|535.11 346|0.81|0.45|535.63 340|0.81|0.49|536.21 342|0.81|0.26|536.77
        344|0.81|0.44|537.33 350|0.81|0.00|537.93 359|0.81|0.47|538.48 5|0.81|0.12|539.04 4|0.58|-0.27|539.65 359|0.81|0.26|540.21 349|0.57|-1.10|540.90
        343|0.40|-0.41|541.73 350|0.81|-0.06|542.39 4|0.81|-0.02|543.01 5|0.81|0.11|543.69 355|0.81|-0.11|544.37 337|0.81|0.76|544.97 327|0.61|0.40|545.53
        328|0.81|0.33|546.21 338|0.81|0.35|546.86 354|0.81|0.62|547.58 354|0.81|0.49|548.27 352|0.81|0.32|548.93 356|0.81|0.29|549.60
        """,
    )

    /** "Ovde sam" u holu Kule pred tremom (509,7 s), pa koraci; od 531,6 s su koraci na snimku u ravni plana AMF-a. */
    private fun porchLocator(destination: PdrPlace? = null): PdrLocator =
        PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            this.destination = destination
            setPosition(PdrPlace("KULA", 0), Offset(0.38798076f, 0.40646425f), measure = false)
        }

    @Test
    fun kulaToAmf_throughPorchWithoutDestination_asksLevel_lowerChosenAfterWalking_pointOnBasementCorridor() {
        val locator = porchLocator()
        var asked: LevelPrompt? = null
        for (s in porchDownSteps) {
            locator.walk(if (s.timeS >= 531.6) "AMF" else "KULA", s)
            if (asked == null) asked = locator.levelPrompt
        }
        assertEquals(LevelPrompt("AMF", 0, -1), asked)
        // Tačka je (kao na telefonu) otišla bočnim krakom u prizemlje; pitanje i dalje čeka.
        assertEquals(PdrPlace("AMF", 0), locator.place)
        assertEquals(asked, locator.levelPrompt)
        // Odgovor posle ~13 koraka od podesta: tačka niz srednji krak i hodnikom −1 ka severu (kao korisnik).
        assertNotNull(locator.selectLevel(-1))
        assertNull(locator.levelPrompt)
        assertEquals(PdrPlace("AMF", -1), locator.place)
        val at = checkNotNull(locator.match).point
        assertTrue("${at.from.id} ${at.to.id}", "AMF-m1-H257" in at.from.id || "AMF-m1-H257" in at.to.id)
        // Sišao je krakom (gazišta - sporije od hoda) i izašao u hodnik severno od dna kraka.
        assertTrue("${at.y}", at.y < node("AMF-m1-S1").y)
    }

    @Test
    fun kulaToAmf_throughPorch_levelPrompt_upperChosen_staysAndNoQuestionWithDestination() {
        val locator = porchLocator()
        porchDownSteps.take(32).forEach { locator.walk(if (it.timeS >= 531.6) "AMF" else "KULA", it) }
        assertNotNull(locator.levelPrompt)
        val before = locator.position()
        assertNull(locator.selectLevel(0))
        assertNull(locator.levelPrompt)
        assertEquals(PdrPlace("AMF", 0), locator.place)
        assertEquals(before, locator.position())
        // Odredište u AMF-u bira nivo samo - bez pitanja (Biblioteka na −1).
        val toLibrary = porchLocator(destination = PdrPlace("AMF", -1))
        porchDownSteps.forEach { toLibrary.walk(if (it.timeS >= 531.6) "AMF" else "KULA", it) }
        assertNull(toLibrary.levelPrompt)
        assertEquals(PdrPlace("AMF", -1), toLibrary.place)
        // "Ovde sam" sklanja pitanje.
        val marked = porchLocator()
        porchDownSteps.take(32).forEach { marked.walk(if (it.timeS >= 531.6) "AMF" else "KULA", it) }
        assertNotNull(marked.levelPrompt)
        marked.setPosition(PdrPlace("AMF", -1), Offset(node("AMF-m1-H257_154").x, node("AMF-m1-H257_154").y), measure = false)
        assertNull(marked.levelPrompt)
        assertNull(marked.selectLevel(-1))
    }

    /** Lokator na čvoru [id] (kao posle starta) i koraci [recorded] u zgradi [buildingId]; za svaki korak (vreme, na stepeništu). */
    private fun PdrLocator.replaySteps(buildingId: String, recorded: List<TimedStep>): List<Pair<Double, Boolean>> =
        recorded.map { walk(buildingId, it); it.timeS to onStairs }

    /**
     * Teren 03.11.2026 popodne (hod-20261103-163638, 440-492 s, NTP-117 -> NTP-307): S2 sa I na III, odredište NTP III. Okret ka
     * glavnom hodniku na III je bio na istu stranu kao na međupodestu, pa je tačka 8 koraka išla podestom sprata ka kraku za IV
     * ("Zaglavila se tačka pri izlasku iz S2"). Na spratu odredišta okret je izlazak; posle izlaska tačka ne ulazi opet na S2.
     */
    @Test
    fun ntpS2_arrivingOnDestinationFloor_leavesStairsOnTurn() {
        val recorded = timedSteps(
            """
            313|0.78|0.46|440.00 325|0.78|-0.47|440.67 349|0.78|0.15|441.36 15|0.78|-0.54|441.93 43|0.78|-0.63|442.59 62|0.77|-0.36|443.20
            79|0.78|-1.23|443.80 76|0.78|-0.74|444.38 64|0.78|-0.30|445.04 63|0.78|-0.12|445.57 74|0.78|-1.04|446.27 86|0.78|-0.08|446.95
            87|0.78|0.79|447.51 83|0.78|0.08|448.11 84|0.78|0.52|448.69 89|0.78|0.21|449.29 93|0.78|0.51|449.86 96|0.78|0.26|450.47
            99|0.78|0.63|451.03 101|0.78|1.03|451.64 102|0.78|0.57|452.25 103|0.78|0.02|453.05 117|0.78|-0.20|453.90 146|0.78|-1.01|454.54
            187|0.78|-0.81|455.23 220|0.66|-0.38|455.80 254|0.78|-0.42|456.06 268|0.78|-0.89|456.62 276|0.78|0.04|457.22 281|0.19|-0.02|457.82
            284|0.78|0.20|458.51 285|0.78|0.48|459.11 285|0.78|0.58|459.73 285|0.78|0.51|460.29 282|0.78|0.32|460.90 280|0.78|0.96|461.48
            282|0.78|0.55|462.12 289|0.78|0.68|462.77 300|0.78|-0.05|463.54 322|0.78|-0.55|464.32 355|0.78|-0.42|464.97 32|0.78|-0.08|465.48
            63|0.78|-0.80|466.14 83|0.78|-0.28|466.79 97|0.78|0.75|467.39 106|0.78|-0.10|468.04 110|0.78|0.37|468.70 111|0.78|0.23|469.39
            110|0.78|0.59|470.07 101|0.78|0.45|470.76 97|0.78|1.00|471.40 98|0.78|0.59|472.00 100|0.78|0.79|472.66 106|0.78|0.25|473.58
            117|0.78|-0.05|474.39 141|0.78|-0.72|475.09 179|0.78|-0.76|475.78 204|0.78|-0.59|476.42 232|0.78|-0.89|476.97 259|0.78|-0.22|477.67
            271|0.78|0.95|478.28 275|0.78|0.58|478.93 273|0.78|0.67|479.52 270|0.78|0.11|480.14 269|0.78|0.52|480.77 267|0.78|0.45|481.43
            265|0.78|0.76|481.98 269|0.78|0.68|482.59 274|0.78|0.19|483.19 278|0.78|0.26|483.81 282|0.78|0.26|484.50 292|0.78|-0.15|485.08
            318|0.78|-0.19|485.65 339|0.78|-0.19|486.23 354|0.78|0.08|486.71 10|0.78|-0.07|487.32 25|0.78|-0.12|487.87 36|0.78|-0.35|488.48
            34|0.78|0.05|489.03 35|0.78|-0.32|489.60 36|0.78|-0.30|490.16 34|0.78|-0.49|490.78 34|0.78|-0.56|491.34 31|0.78|-0.67|491.98
            """,
        )
        val toDestination = locatorAt("NTP-1-M1608").apply { destination = PdrPlace("NTP", 3) }
        val states = toDestination.replaySteps("NTP", recorded)
        assertEquals(PdrPlace("NTP", 3), toDestination.place)
        assertTrue("$states", states.filter { it.first >= 486.7 }.none { it.second })
        // Bez odredišta (ili sa odredištem više) okret na istu stranu je i dalje podest sprata ka sledećem kraku.
        val noDestination = locatorAt("NTP-1-M1608")
        val before = noDestination.replaySteps("NTP", recorded)
        assertEquals(PdrPlace("NTP", 3), noDestination.place)
        assertTrue("$before", before.single { it.first == 487.87 }.second)
    }

    /**
     * Teren 03.11.2026 popodne (hod-20261103-163638, 655-693 s, izlazak iz NTP-a): na vrhu S1 na III par sitnih koraka i okret (31°,
     * 18° naspram kraka ~90°) - "koraci van kraka", tačka nazad u hodnik i ponovljenim koracima do dna kraka naviše. Silazak koji je
     * odmah usledio (13 koraka sa znakom 0,4-1,2, pravcem kraka) nije prepoznat - na isto stepenište se ne ulazi dok se tačka ne
     * udalji 3 m; korisnik je na II sprat tačku postavio ručno.
     */
    @Test
    fun ntpS1_descentRightAfterOffFlightBounce_resumes() {
        val recorded = timedSteps(
            """
            18|0.78|-0.18|656.23 17|0.76|-0.67|656.97 17|0.62|-0.58|657.55 27|0.56|-0.70|658.34 43|0.78|-0.69|659.27
            52|0.78|-0.27|659.96 59|0.20|-0.27|660.57 67|0.26|-0.42|660.84 57|0.39|-0.81|661.32 31|0.49|-1.05|662.01 18|0.78|-0.75|662.77
            16|0.70|-0.41|663.41 33|0.78|0.24|663.89 58|0.78|-0.47|664.65 72|0.78|0.37|665.32 78|0.78|0.86|665.93 78|0.78|0.98|666.59
            78|0.78|0.89|667.20 81|0.78|1.23|667.83 79|0.78|1.21|668.38 75|0.78|0.90|669.02 76|0.78|0.55|669.57 76|0.78|0.98|670.15
            74|0.78|0.61|670.75 70|0.78|0.78|671.35 68|0.78|0.90|671.95 71|0.78|1.18|672.57 66|0.78|0.41|673.07 53|0.78|0.49|673.60
            38|0.78|-0.08|674.06 7|0.78|0.07|674.75 346|0.78|-0.27|675.32 322|0.70|-0.23|676.11
            """,
        )
        // Posle ovoga je korisnik na međupodestu stajao 6 s i dvaput označio mesto na planu III - sprat se tu ne proverava.
        val locator = locatorAt("NTP-3-M595")
        val states = locator.replaySteps("NTP", recorded)
        assertTrue("$states", states.filter { it.first in 667.0..676.2 }.all { it.second })
        assertEquals(PdrPlace("NTP", 3), locator.place)
    }

    /**
     * Teren 02.11.2026 popodne (hod-20261102-162854, 595-609 s, F II -> I ka pasareli): "Ovde sam" usred kraka naniže, pa koraci
     * niz krak (82-99°), okret na međupodestu i drugi krak. Prvi koraci posle stajanja imaju slab znak silaska (0,05, −0,19, −0,61),
     * pa je provera vraćala tačku na sprat (dvaput) - korisnik: "ne funkcioniše baš stvarno ono ovde sam". Pravac kraka potvrđuje.
     */
    @Test
    fun hereOnFlight_fSecondFloor_weakGaitAlongFlight_descends() {
        val recorded = timedSteps(
            """
            82|0.75|0.05|595.92 86|0.77|-0.19|596.82 99|0.77|-0.61|597.34 132|0.77|-0.57|597.89 168|0.77|-0.50|598.60
            198|0.17|-0.87|599.22 231|0.17|-1.21|599.98 250|0.77|-0.51|600.73 259|0.77|0.16|601.42 260|0.77|0.66|602.06
            261|0.77|0.33|602.68 262|0.77|0.57|603.42 264|0.77|0.38|604.06 267|0.49|-0.33|604.35 268|0.77|0.15|604.72
            268|0.77|0.74|605.37 267|0.77|0.73|605.98 264|0.77|0.43|606.63 262|0.77|0.22|607.27 262|0.77|0.73|607.90
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("F", 2), Offset(0.7472999f, 0.65441203f), measure = false, timeNs = 595_540_000_000L)
        }
        val reasons = recorded.mapNotNull { locator.walk("F", it) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("F", 1), locator.place)
    }

    /**
     * Teren 01.12.2026 (hod-20261201-113823, 389-402 s, ITCA1 -> ITCS-03): "Ovde sam" na međupodestu ITC III -> II (krak 0,92), pa okret
     * udesno (188 -> 334°) i drugi krak naniže ka severu. Provera posle dodira je tražila pravac prvog kraka (180°) - "nije na kraku,
     * nazad na sprat": tačka je hodala po III, a korisnik je sišao na II i tamo je označio ručno.
     */
    @Test
    fun hereOnLanding_itcThird_turnToSecondFlight_descends() {
        val recorded = timedSteps(
            """
            188|0.54|-1.49|391.19 212|0.70|-0.84|392.00 260|0.80|-0.09|392.61 288|0.45|-0.65|393.37 312|0.36|-0.23|394.21
            334|0.80|-0.29|395.08 340|0.80|0.66|395.78 341|0.80|1.06|396.39 347|0.80|0.48|397.12 351|0.80|0.57|397.81
            354|0.80|0.56|398.50 358|0.80|0.64|399.20
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("ITC", 3), Offset(0.48580867f, 0.64869106f), measure = false, timeNs = 389_580_000_000L)
        }
        val reasons = recorded.mapNotNull { locator.walk("ITC", it) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("ITC", 2), locator.place)
    }

    /**
     * Teren 01.12.2026 popodne (hod-20261201-154948, 219-230 s, ITCA1 -> ITC 003): "Ovde sam" na sredini međupodesta ITC III
     * (između krakova, ne na kraku), okrenut je stojeći, pa je prvi korak već 335° (krak naniže 180°, drugi krak 0°). Dodir nije
     * bio na stepeništu, tačka je pala na vrata toaleta i hodala po III, a korisnik je sišao na II ("itc-landing: Ne radi").
     */
    @Test
    fun hereOnLanding_alreadyTurned_descendsSecondFlight() {
        val recorded = timedSteps(
            """
            335|0.71|-1.29|221.20 335|0.80|0.13|221.97 336|0.80|-0.60|223.06 337|0.80|0.71|223.73 341|0.80|0.87|224.41
            343|0.80|0.62|225.12 345|0.80|0.73|225.78 347|0.80|0.68|226.50 347|0.80|1.07|227.16 347|0.80|1.29|227.84
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            destination = PdrPlace("ITC", 0)
            setPosition(PdrPlace("ITC", 3), Offset(0.46634915f, 0.662488f), measure = false, timeNs = 219_240_000_000L)
        }
        val reasons = recorded.mapNotNull { locator.walk("ITC", it) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("ITC", 2), locator.place)
    }

    /**
     * Isti dodir i okret, ali bez znaka silaska (nazad uz krak naniže, ka III) - na kraju na III (okret posle 5 koraka kratko
     * promeni sprat na II, provera posle 7 koraka ga vraća).
     */
    @Test
    fun hereOnLanding_alreadyTurned_climbingBack_staysOnFloor() {
        val recorded = timedSteps(
            """
            335|0.71|-1.29|221.20 335|0.80|-0.80|221.97 336|0.80|-0.60|223.06 337|0.80|-0.90|223.73 341|0.80|-0.70|224.41
            343|0.80|-1.10|225.12 345|0.80|-0.50|225.78 347|0.80|-0.30|226.50 347|0.80|0.10|227.16 347|0.80|-0.20|227.84
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            destination = PdrPlace("ITC", 0)
            setPosition(PdrPlace("ITC", 3), Offset(0.46634915f, 0.662488f), measure = false, timeNs = 219_240_000_000L)
        }
        recorded.forEach { locator.walk("ITC", it) }
        assertEquals(PdrPlace("ITC", 3), locator.place)
    }

    /**
     * Ispravka iz hodnika po grupi zgrada: NB, AMF, Kula, F i ITC dele jednu, NTP ima svoju (teren 02.11.2026 popodne: iz NB-a
     * doneto +18,5°, a u NTP-u je kompas grešio na drugu stranu). Pri povratku se vraća odložena ispravka.
     */
    @Test
    fun corridorBias_separateForNtp_restoredOnReturn() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths)
        fun at(id: String) = node(id).let { locator.setPosition(PdrPlace(it.buildingId, it.floor), Offset(it.x, it.y), measure = false) }
        at("NB-0-ULAZ")
        locator.restoreBias(0f, corridorDeg = 15f)
        at("KULA-0-PROLAZ-NB")
        assertEquals(15f, locator.corridorBiasDeg, 1e-3f)
        at("NTP-0-ULAZ")
        assertEquals(0f, locator.corridorBiasDeg, 1e-3f)
        at("AMF-m1-ULAZ")
        assertEquals(15f, locator.corridorBiasDeg, 1e-3f)
    }

    /**
     * Teren 02.11.2026 popodne (NTP S1, P -> II, snimak ekrana I sprata): ruta sa kraka na krak je išla "okolo" kroz glavni
     * hodnik. Na I-IV spratu NTP-a dno kraka naniže i dno kraka naviše spaja ivica preko podesta sprata (samo za rutu, kao NB).
     */
    @Test
    fun ntpFloorLanding_routeStaysOnStairs() {
        for (f in 1..4) for (s in listOf("S1", "S2", "S3")) {
            val edge = checkNotNull(graph.edge("NTP-$f-$s", "NTP-$f-$s-D")) { "NTP-$f-$s" }
            assertTrue(graph.routeOnly(edge))
        }
        assertNull(graph.edge("NTP-5-S1", "NTP-5-S1-D"))
        // P -> II: kroz I sprat bez čvora hodnika.
        val route = checkNotNull(graph.route("NTP-0-S1", "NTP-2-S1-D"))
        assertTrue(route.nodes.map { it.id }.toString(), route.nodes.none { it.floor == 1 && it.type == NodeType.HODNIK })
    }

    /**
     * Teren 02.11.2026 (731-752 s, zadatak 307 -> F 214): "Ovde sam" usred kraka naniže sa III sprata NB-a. Tačka je otišla na
     * najbližu ivicu grafa (vrata 307), silazak nije prepoznat (kompas u stepeništu ~55° pored kraka). Korisnik: "da dugme Ovde
     * sam radi i na stepenicama" - tačka ostaje na kraku i silazi.
     */
    @Test
    fun hereOnFlight_nbThirdFloor_descendsToSecond() {
        val recorded = timedSteps(
            """
            307|0.54|-0.15|732.43 309|0.78|0.15|733.12 313|0.78|0.59|733.77 306|0.78|0.47|734.31 289|0.78|0.22|734.99
            273|0.78|1.05|735.52 265|0.78|0.84|736.13 256|0.78|-0.13|736.69 234|0.78|-0.02|738.06 225|0.78|1.07|738.66
            215|0.78|1.04|739.26 211|0.78|1.21|739.89 204|0.78|1.01|740.59 192|0.78|0.29|741.13 163|0.78|-0.20|741.90
            137|0.78|0.50|742.85 126|0.78|0.81|743.54 122|0.78|0.67|744.21 124|0.78|1.40|744.78 125|0.78|0.97|745.45
            126|0.78|0.87|746.06 124|0.78|0.74|746.71 124|0.78|0.56|747.38 122|0.78|0.91|748.08 120|0.78|0.98|748.75
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 3), Offset(0.48814556f, 0.12767223f), measure = false, timeNs = 731_850_000_000L)
        }
        // Tačka je na kraku, ne na vratima 307.
        assertNull(locator.match)
        // Korak pre dodira (zadržan dok je stajao) se ne računa.
        assertNull(locator.walk("NB", TimedStep(300f, 0.78f, 0f, 731.30)))
        val reasons = recorded.mapNotNull { locator.walk("NB", it) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NB", 2), locator.place)
    }

    /**
     * Replay 17.10.2026 (hod-20261017-124648, 19-36 s): "Ovde sam" na vrhu S1 NTP-a pao je na crtež kraka, a korisnik je hodao
     * po III spratu (posle 2 koraka okret ~200°). Tačka posle provere prvih koraka ostaje na spratu.
     */
    @Test
    fun hereOnFlight_ntpWalksAwayOnFloor_staysOnFloor() {
        val recorded = timedSteps(
            """
            47|0.22|0|21.08 45|0.17|0|21.80 360|0.48|0|22.34 279|0.75|0|23.09 247|0.75|0|23.74
            237|0.75|0|24.41 243|0.75|0|25.15 246|0.75|0|25.78 249|0.75|0|26.47 249|0.75|0|27.14
            251|0.75|0|27.78 255|0.75|0|28.37 258|0.75|0|28.94 261|0.75|0|29.52 257|0.75|0|30.17
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NTP", 3), Offset(0.57790536f, 0.47203702f), measure = false, timeNs = 19_600_000_000L)
        }
        val reasons = recorded.mapNotNull { locator.walk("NTP", it) }
        assertTrue("$reasons", PlaceReason.STEPENICE !in reasons)
        assertEquals(PdrPlace("NTP", 3), locator.place)
        assertFalse(locator.onStairs)
    }

    /**
     * Teren 02.11.2026 (760-816 s): NB II -> I i I -> P sa telefonom u ruci; kompas u stepeništu je krakove video ~60° (II -> I)
     * i 60° / 85° (I -> P) pored ose. Ulazak sa vrha kraka i promena sprata nisu prepoznati - "Ovde sam" na svakom spratu. Znak
     * ubrzanja jasno pokazuje silazak.
     */
    @Test
    fun nbDescent_compassFarOffOnStairs_floorsByGait() {
        val secondToFirst = timedSteps(
            """
            305|0.78|-0.05|761.41 303|0.78|0.42|761.87 304|0.78|0.64|762.53 303|0.78|1.19|763.12 299|0.78|1.39|763.73
            296|0.78|1.09|764.29 300|0.78|1.18|764.87 303|0.78|1.42|765.47 304|0.78|0.97|766.07 303|0.78|1.05|766.71
            297|0.78|1.04|767.35 285|0.78|0.49|768.10 269|0.78|0.35|768.57 244|0.78|0.79|769.18 223|0.78|0.75|769.83
            209|0.36|-0.27|770.29 202|0.39|0.22|770.59 185|0.78|0.14|770.96 174|0.48|0.58|771.54 160|0.78|0.29|772.27
            151|0.49|0.34|772.84 136|0.78|-0.16|773.98 128|0.78|1.17|774.66 121|0.78|0.85|775.32 120|0.78|0.46|776.02
            121|0.78|0.43|776.64 123|0.78|0.52|777.33 122|0.78|0.93|778.03 120|0.78|0.76|778.69 120|0.78|1.07|779.30
            """,
        )
        val firstToGround = timedSteps(
            """
            286|0.52|0.08|789.77 290|0.36|-0.63|790.06 305|0.21|-0.59|790.62 306|0.78|-0.02|791.46 306|0.78|0.79|792.08
            305|0.78|0.76|792.63 303|0.78|1.19|793.24 301|0.78|0.88|793.89 297|0.78|0.86|794.51 294|0.78|1.04|795.24
            292|0.78|0.76|795.84 287|0.78|1.41|796.39 280|0.78|0.69|796.87 270|0.78|0.23|797.27 258|0.78|0.30|797.81
            232|0.78|0.04|798.25 211|0.78|1.12|798.82 202|0.78|0.20|799.34 194|0.16|1.02|799.93 178|0.78|-0.18|800.60
            165|0.41|1.01|801.10 136|0.78|0.07|801.88 122|0.78|1.12|802.58 111|0.78|1.38|803.21 105|0.78|0.68|803.81
            99|0.78|1.24|804.44 95|0.78|1.01|805.04 90|0.78|1.67|805.62 90|0.78|1.53|806.20 94|0.78|1.90|806.79
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("NB", 2), Offset(0.4983125f, 0.29646719f), measure = false)
        }
        assertEquals(listOf(PlaceReason.STEPENICE), secondToFirst.mapNotNull { locator.walk("NB", it) })
        assertEquals(PdrPlace("NB", 1), locator.place)
        locator.setPosition(PdrPlace("NB", 1), Offset(0.492872f, 0.2734915f), measure = false)
        assertEquals(listOf(PlaceReason.STEPENICE), firstToGround.mapNotNull { locator.walk("NB", it) })
        assertEquals(PdrPlace("NB", 0), locator.place)
    }

    /**
     * Teren 31.10.2026 (360-384 s, zadatak A2 -> 307): od zadnjih vrata A2 hodnikom iza amfiteatara u stakleni prolaz ka NB-u, pa
     * sa međupodesta krakom na I sprat. S3 (ka L1) je visio 4 m niz hodnik uporedo sa prolazom - tačka je ušla na S3. Posle
     * prolaza tačka na čvoru prolaza I sprata nije imala ivicu za map-matching (zalepila se za toalet) - sada ide krakom.
     */
    @Test
    fun amfBehindA2_throughGlassPassage_upFlightToNbFirstFloor() {
        val recorded = timedSteps(
            """
            163|0.26|-0.95|360.60 160|0.22|-1.20|361.72 161|0.82|-0.60|362.28 162|0.62|-0.25|363.00 160|0.82|-0.84|363.62
            153|0.82|-0.08|364.26 150|0.82|0.62|364.82 163|0.82|0.26|365.56 173|0.82|0.59|366.22 175|0.82|0.05|366.96
            174|0.82|-0.05|367.76 176|0.82|-0.17|368.62 174|0.82|0.14|369.36 174|0.82|-0.15|370.08 179|0.82|0.76|370.72
            174|0.82|0.56|371.53 173|0.82|0.27|372.34 176|0.82|0.21|373.05 176|0.82|-0.10|373.67 177|0.82|-0.38|374.27
            177|0.74|-0.53|374.83 175|0.82|-0.35|375.49 177|0.82|-0.21|376.15 178|0.71|-0.47|376.93 179|0.82|-0.18|377.59
            179|0.82|-0.48|378.34 176|0.82|0.00|379.01 174|0.82|-0.44|379.70 174|0.82|0.77|380.29 175|0.82|0.29|380.92
            174|0.82|0.98|381.54 174|0.82|0.50|382.18 174|0.82|1.12|382.80 175|0.82|0.52|383.45
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", 0), Offset(0.7561f, 0.84839f), measure = false)
            destination = PdrPlace("NB", 3)
        }
        var onAmfStairs = false
        val reasons = recorded.mapNotNull { s ->
            locator.walk(if (locator.place.buildingId == "NB") "NB" else "AMF", s).also {
                if (locator.place.buildingId == "AMF" && locator.onStairs) onAmfStairs = true
            }
        }
        assertTrue("na S3", !onAmfStairs)
        assertTrue("$reasons", PlaceReason.PROLAZ in reasons)
        assertEquals(PdrPlace("NB", 1), locator.place)
        // Krakom do I sprata, ne na toalet pored stepeništa.
        assertTrue(locator.match?.point?.let { it.from.type != NodeType.PROSTORIJA && it.to.type != NodeType.PROSTORIJA } ?: true)
    }

    /**
     * Teren 31.10.2026, glavni ulaz FTN-a u NTP-u: koraci su kod vrata promašili pravac (~50°), a GPS je prošao kroz vrata (4,9 m
     * iza, 1,6 m u stranu, tačnost 5 m) - ulazak po GPS-u. GPS uz zid (plitko ili u stranu od vrata) nije ulazak.
     * Teren 02.12.2026 (ITC glavni ulaz): GPS je liniju vrata prešao koso, ~7 m u stranu (zagladio skretanje sa staze uz fasadu),
     * pa iza vrata išao njihovim pravcem - i to je ulazak (lokacije sa snimka, dubina / bočno).
     */
    @Test
    fun gpsThroughMainNtpDoor_enters_gpsAlongWall_doesNot() {
        val door = graph.position(node("K-U-NTP-3"))
        val inside = graph.position(node("NTP-0-ULAZ"))
        val next = graph.neighbors("NTP-0-ULAZ").map { it.first }.first { it.buildingId == "NTP" }.let { graph.position(it) }
        val len = distance(inside, next)
        val inward = PointM((next.x - inside.x) / len, (next.y - inside.y) / len)
        val side = PointM(inward.y, -inward.x)
        fun at(depth: Double, lateral: Double) = PointM(door.x + inward.x * depth + side.x * lateral, door.y + inward.y * depth + side.y * lateral)
        // ("Ovde sam" napolju, lokacije, ulazak). GPS daleko od označenog mesta se posle "Ovde sam" ne koristi - start je uz prvu lokaciju.
        for ((start, fixes, enters) in listOf(
            Triple(at(-2.0, 0.0), listOf(at(1.0, 1.0), at(2.5, 1.2), at(4.3, 1.4)), true),
            Triple(at(-2.0, 0.0), listOf(at(1.0, -6.0), at(1.0, -2.0), at(1.0, 2.0), at(1.0, 6.0)), false),
            Triple(at(-2.0, 0.0), listOf(at(2.0, 5.0), at(3.5, 5.0), at(4.5, 5.0)), false),
            // Sa strane na kojoj je zid NTP-a ravan (na drugoj je ispred vrata uvučen deo zgrade).
            Triple(
                at(-5.0, -8.1),
                listOf(at(-3.4, -8.1), at(-2.2, -7.7), at(-1.1, -7.3), at(0.1, -6.9), at(1.6, -5.7), at(3.1, -4.1), at(4.3, -2.9), at(5.7, -2.0)),
                true,
            ),
        )) {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace.CAMPUS, campusOffset(start))
            }
            val reasons = fixes.mapIndexedNotNull { i, p -> locator.onGps(GpsFix(p, 5f, elapsedNs = (i + 1) * 1_000_000_000L), tracking = true) }
            assertEquals("$fixes", if (enters) listOf(PlaceReason.ULAZ) else emptyList(), reasons)
            assertEquals(if (enters) PdrPlace("NTP", 0) else PdrPlace.CAMPUS, locator.place)
        }
    }

    /**
     * Teren 28.10.2026 (hod-20261028-100906, 513-564 s): na II spratu Kule šetao hodnikom uz jezgro i okretao se (znak stepenica
     * −0,95..0,46), pa spiralom na I (znak 0,6-1,6). Okret ~350° na II je bio "pun krug" -> I sprat 15 s pre pravog silaska.
     */
    @Test
    fun kulaSecondFloor_turningWithoutStairGait_floorChangesOnlyOnStairs() {
        val recorded = steps(
            """
            227|0.46|0.25 211|0.44|0.40 201|0.25|0.32 201|0.76|-0.19 199|0.22|0.33 203|0.32|-0.08 213|0.72|0.16 224|0.74|0.46
            235|0.42|-0.01 250|0.76|0.03 263|0.76|0.32 275|0.76|0.69 287|0.76|0.41 293|0.73|0.46 303|0.70|-0.22 15|0.76|-0.95
            64|0.76|0.03 108|0.65|0.02 109|0.75|0.11 95|0.35|-0.40 76|0.31|-0.78 52|0.32|-0.02 34|0.24|-0.44 26|0.64|-0.13
            20|0.50|-0.05 17|0.76|-0.38 19|0.36|-0.22 20|0.16|-0.19 29|0.30|-0.48 18|0.16|-0.10 318|0.45|-0.95 263|0.36|-0.54
            165|0.59|-0.03 147|0.18|0.07 137|0.24|-0.58 129|0.23|-0.20 122|0.23|-0.15 119|0.76|0.62 125|0.76|0.70 130|0.76|0.24
            129|0.76|1.36 124|0.76|1.40 117|0.76|1.06 100|0.76|0.91 76|0.76|0.75 43|0.76|0.50 29|0.76|1.65 10|0.76|1.09
            349|0.20|0.47 324|0.76|0.52 311|0.76|1.13 303|0.76|1.16 299|0.76|1.51 299|0.76|0.98 294|0.76|0.93 279|0.76|0.22
            259|0.76|0.32 250|0.76|0.92 259|0.76|0.61 277|0.76|1.00 312|0.76|-0.31 10|0.19|-0.58 54|0.16|-0.73
            """,
        )
        val firstStair = 37
        // Šetanje po II: ni od čvora stepeništa, ni posle okreta - sprat ostaje.
        val walking = locatorAt("KULA-2-S")
        val reasons = recorded.take(firstStair).mapNotNull { (h, len, gait) -> walking.step(planAzimuth("KULA", h), len, stairScore = gait) }
        assertTrue("$reasons", PlaceReason.STEPENICE !in reasons)
        assertEquals(PdrPlace("KULA", 2), walking.place)
        // Silazak sa početka stepeništa (gde je korisnik tada bio).
        val descent = locatorAt("KULA-2-S")
        val down = recorded.drop(firstStair).mapNotNull { (h, len, gait) -> descent.step(planAzimuth("KULA", h), len, stairScore = gait) }
        assertEquals("$down", listOf(PlaceReason.STEPENICE), down)
        assertEquals(PdrPlace("KULA", 1), descent.place)
    }

    /**
     * Teren 28.10.2026 (hod-20261028-100906, 576-598 s, kula-down): "Ovde sam" ~3 m pre prvog stepenika na I spratu Kule, 5 koraka
     * po podestu (znak −0,65..0,04), pa spiralom u prizemlje. Koraci po podestu su brojani kao gazišta, prvi krak je "završen"
     * pre skretanja, a tačka je sišla sa spirale u prolaz ka NB-u (korisnik: "Nije uspelo iz nekog razloga").
     */
    @Test
    fun kulaSpiral_landingStepsBeforeFirstTread_descentReachesGroundFloor() {
        val recorded = steps(
            """
            91|0.63|-0.65 91|0.76|0.04 87|0.24|-0.48 88|0.76|-0.09 99|0.63|-0.02 110|0.76|0.67 116|0.76|1.03 119|0.76|0.97
            119|0.76|0.45 117|0.76|0.88 113|0.76|0.52 99|0.76|0.51 65|0.76|1.10 39|0.76|1.12 11|0.76|1.36 349|0.76|0.87
            324|0.76|0.36 312|0.76|0.95 301|0.76|0.62 299|0.76|0.85 294|0.76|0.78 284|0.76|1.26 271|0.76|0.75 260|0.25|0.25
            242|0.76|-0.27 237|0.76|0.73 243|0.76|0.60 258|0.76|0.56 287|0.35|-0.79 315|0.37|-0.74 345|0.76|-0.78
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 1), Offset(0.49695125f, 0.564943f), measure = false)
        }
        val reasons = recorded.mapNotNull { (h, len, gait) -> locator.step(planAzimuth("KULA", h), len, stairScore = gait) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("KULA", 0), locator.place)
    }

    /** Hod pored stepeništa pravcem prvog kraka naniže (bez znaka stepenica) nije silazak - sprat ostaje. */
    @Test
    fun kulaSpiral_corridorPastStairsWithoutStairGait_staysOnFloor() {
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("KULA", 1), Offset(0.49695125f, 0.564943f), measure = false)
        }
        // Istok sa stepeništa je i prolaz ka NB-u (isti sprat).
        val reasons = (1..14).mapNotNull { locator.step(planAzimuth("KULA", 90f), stepM, stairScore = -0.2f) }
        assertTrue("$reasons", PlaceReason.STEPENICE !in reasons)
        assertEquals(1, locator.place.floor)
    }

    /** Kruženje hodnikom oko jezgra Kule (IV sprat, strane od 10 koraka) nije stepenište. */
    @Test
    fun kulaCorridorLoopAroundCore_noFloorChange() {
        val locator = locatorAt("KULA-4-S")
        val azimuths = (0 until 4).flatMap { side -> List(10) { 330f + 90f * side } } + List(10) { 330f }
        val reasons = azimuths.mapNotNull { locator.step(it, stepM) }
        assertTrue("$reasons", reasons.none { it == PlaceReason.STEPENICE })
        assertEquals("$reasons", PdrPlace("KULA", 4), locator.place)
    }

    /**
     * Teren 19.10.2026 (hod-20261019-114033, 389-414 s, kula-up): "Ovde sam" uz stepenište Kule, pa spiralom gore u smeru
     * kazaljke na I sprat i prolazom u NB. Prvi krak ide ka prolazu u NB - tačka je na prvim stepenicima prošla u NB i nazad,
     * a koraci za pun krug su se pri svakom prelazu brisali (sprat se nije promenio, "Ovde sam" posle toga na NB I sprat).
     */
    @Test
    fun kulaSpiralStairs_pointPassesIntoNbOnFirstSteps_fullTurnStillCounts() {
        val azimuths = listOf(
            250.4, 247.6, 266.3, 300.1, 319.4, 338.3, 340.4, 339.1, 337.4, 341.7, 353.1, 15.5, 41.6, 68.8, 87.9, 110.4, 127.5,
            138.7, 141.6, 142.5, 150.9, 158.2, 164.8, 176.3, 195.0, 213.6, 237.5, 252.0, 270.3, 285.6, 297.9, 305.2, 313.6,
            320.1, 322.0, 323.2, 328.5, 333.5,
        ).map { it.toFloat() }
        val lengths = List(azimuths.size) { 0.75f }.toMutableList().apply { this[2] = 0.31f; this[25] = 0.25f; this[37] = 0.57f }
        val locator = locatorAt("KULA-0-S")
        locator.restoreBias(-12.47f)
        val reasons = azimuths.indices.mapNotNull { locator.step(azimuths[it], lengths[it]) }
        assertTrue("$reasons", PlaceReason.STEPENICE in reasons)
        assertEquals("$reasons", 1, locator.place.floor)
    }

    /**
     * Teren 19.10.2026 (hod-20261019-122528, 1037-1077 s, n-liftout): liftom V -> P, iz L1 gore, pa dijagonalno preko hola
     * prizemlja NTP-a ka predvorju "ULAZ - FTN". Tačka je išla hodnikom uz zid do S1 i zaglavila se na kraju ivice (promašaj
     * 9 m) - hol je otvoren prostor, tačka u njemu ide slobodno. Azimuti i dužine koraka sa snimka (ispravka −6,3°).
     */
    @Test
    fun ntpHall_diagonalFromLiftTowardFrontHall_freeInOpenArea() {
        val azimuths = listOf(
            221.4, 227.5, 241.2, 233.3, 218.9, 205.3, 196.2, 194.6, 193.9, 181.2, 179.4, 205.0, 161.1, 160.6, 198.3, 203.8, 207.6,
            204.4, 201.9, 198.4, 191.7, 189.7, 188.4, 185.4, 185.7, 185.0, 181.8, 179.5, 177.8, 178.0, 178.0, 179.0, 177.6, 165.2,
        ).map { it.toFloat() }
        val lengths = listOf(
            0.22, 0.75, 0.75, 0.64, 0.23, 0.16, 0.37, 0.42, 0.34, 0.32, 0.75, 0.37, 0.74, 0.75, 0.75, 0.75, 0.75, 0.75, 0.75, 0.75,
            0.70, 0.75, 0.75, 0.75, 0.75, 0.75, 0.75, 0.75, 0.75, 0.75, 0.29, 0.68, 0.19, 0.25,
        ).map { it.toFloat() }
        val locator = locatorAt("NTP-0-L1A")
        locator.restoreBias(-6.29f)
        azimuths.indices.forEach { locator.step(azimuths[it], lengths[it]) }
        assertEquals(PdrPlace("NTP", 0), locator.place)
        assertTrue("u holu - slobodno", locator.match!!.free)
        // "Ovde sam" na snimku (1077,6 s).
        val marked = graph.placement("NTP").toMeters(0.49174854f, 0.34759235f)
        assertTrue("${distance(locator.position(), marked)} m", distance(locator.position(), marked) < 4.5)
    }

    /**
     * Teren 19.10.2026 (NB -> NTP u džepu, ekran ugašen 415 s): smer zamrznut, a koraci su išli tim smerom - tačka do 23 m od
     * GPS-a, tri GPS skoka. Dok je smer zamrznut, korak napolju ide pravcem kojim se GPS pomerio.
     */
    @Test
    fun headingFrozenOutside_stepsFollowGpsCourse() {
        val start = graph.position(node("K-U-NB-1")).let { PointM(it.x + 10.0, it.y + 20.0) }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace.CAMPUS, campusOffset(start))
        }
        locator.headingFrozen = true
        repeat(30) { i ->
            val gps = PointM(start.x + 0.75 * (i + 1), start.y)
            locator.onGps(GpsFix(gps, 6f, elapsedNs = (i + 1) * 600_000_000L), tracking = true)
            // Smer zamrznut ka severu, korisnik ide na istok.
            locator.step(0f, 0.75f, timeNs = (i + 1) * 600_000_000L)
        }
        val end = PointM(start.x + 0.75 * 30, start.y)
        assertEquals(PdrPlace.CAMPUS, locator.place)
        assertTrue("${distance(locator.position(), end)} m od GPS-a", distance(locator.position(), end) < 3.0)
    }

    /**
     * Teren 28.10.2026 (NB -> NTP u džepu, ekran ugašen ~5 min): ulazak na glavni ulaz FTN-a dobar, pa ~25 m kroz hol ka zapadu
     * - koraci zamrznutim smerom su tačku vodili na drugu stranu ("Ovde sam" 21,9 m), a GPS (tačnost 5-9 m) je pratio hod. U
     * prizemlju, dok je smer zamrznut, korak ide pravcem GPS-a.
     */
    @Test
    fun headingFrozenIndoors_groundFloor_stepsFollowGpsCourse() {
        val start = graph.position(node("NTP-0-ULAZ"))
        // "Ovde sam" na snimku (1543,9 s) - gde je korisnik stvarno bio.
        val end = PointM(49.9, 267.6)
        val n = 32
        val misses = listOf(true, false).map { gps ->
            // Spolja na ulaz (pravac GPS-a u zgradi važi samo posle ulaska).
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace.CAMPUS, campusOffset(graph.position(node("K-U-NTP-3"))), measure = false)
                setPosition(PdrPlace("NTP", 0), Offset(node("NTP-0-ULAZ").x, node("NTP-0-ULAZ").y), measure = false)
            }
            locator.headingFrozen = true
            repeat(n) { i ->
                val t = (i + 1) * 600_000_000L
                val k = (i + 1).toDouble() / n
                val at = PointM(start.x + (end.x - start.x) * k, start.y + (end.y - start.y) * k)
                if (gps) locator.onGps(GpsFix(at, 6f, elapsedNs = t), tracking = true)
                // Smer zamrznut pravcem ulaska (ka jugu, uz zid), korisnik ide kroz hol.
                locator.step(magneticAzimuth(start, PointM(start.x + 2.0, start.y + 10.0)), 0.75f, timeNs = t)
            }
            assertEquals(PdrPlace("NTP", 0), locator.place)
            distance(locator.position(), end)
        }
        // Tačka prati hodnike (prava linija GPS-a ide kroz zidove), pa ne stiže sasvim; zamrznutim smerom je ~25 m daleko.
        val (withGps, frozen) = misses
        assertTrue("$misses", withGps < 12.5 && withGps < frozen - 10)
    }

    /**
     * Teren 21.10.2026 popodne, NB -> NTP u džepu: smer koraka dosledno 40-130° pored pravca GPS-a (pogrešno odstupanje
     * telefona). Na pravoj deonici razlika koja traje 10 s se vraća kao ispravka; kad se slažu - ništa.
     */
    @Test
    fun outsideStepsFarFromGpsCourse_courseError() {
        val start = graph.position(node("K-U-NB-1")).let { PointM(it.x + 10.0, it.y + 20.0) }
        for ((stepGeoDeg, expected) in listOf(0f to 90.0, 90f to null)) {
            val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
                setPosition(PdrPlace.CAMPUS, campusOffset(start))
            }
            var error: Double? = null
            // Korak na 0,5 s (0,7 m), lokacija svake sekunde (kao na telefonu - pravac se meri preko najviše 12 lokacija).
            repeat(80) { i ->
                val t = (i + 1) * 500_000_000L
                // Koraci ka [stepGeoDeg] (geografski), korisnik (GPS) ide na istok.
                locator.step(stepGeoDeg - declination, 0.7f, timeNs = t)
                if (i % 2 == 1) {
                    locator.onGps(GpsFix(PointM(start.x + 0.7 * (i + 1), start.y), 4f, elapsedNs = t), tracking = true)
                    if (error == null) error = locator.courseError(0L)
                }
            }
            if (expected == null) assertEquals(null, error) else assertEquals(expected, error!!, 10.0)
        }
    }

    /**
     * Teren 22.10.2026: napolju pokazivač ~20° ulevo - zajednička ispravka (−17°) je naučena u zgradama, a napolju kompas greši
     * manje. Ispravka napolju se uči iz pravca GPS-a na pravim deonicama (tek posle nekoliko), važi samo napolju.
     */
    @Test
    fun outsideCompassErrorLearnedFromGps_appliedOnlyOutside() {
        val start = graph.position(node("K-U-NB-1")).let { PointM(it.x + 10.0, it.y + 20.0) }
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace.CAMPUS, campusOffset(start))
            restoreHeadingErrors(listOf(17f))
        }
        assertEquals(-17f, locator.headingBiasDeg, 0.01f)
        // Korisnik (GPS) ide tamo-amo istok - zapad po 28 m, kompas napolju +5° (sa zajedničkom ispravkom 17° pored).
        var x = 0.0
        repeat(320) { i ->
            val t = (i + 1) * 500_000_000L
            val east = (i / 40) % 2 == 0
            locator.step((if (east) 95f else 275f) - declination, 0.7f, timeNs = t)
            x += if (east) 0.7 else -0.7
            if (i % 2 == 1) {
                locator.onGps(GpsFix(PointM(start.x + x, start.y), 4f, elapsedNs = t), tracking = true)
                locator.learnOutdoorBias(0L)
                if (i < 30) assertEquals("pre dovoljno deonica", -17f, locator.headingBiasDeg, 0.01f)
            }
        }
        assertEquals(5f, locator.outdoorErrorDeg!!, 1f)
        assertEquals(-5f, locator.headingBiasDeg, 1f)
        // U zgradi važi zajednička.
        locatorAt("NB-0-ULAZ").let { inside ->
            inside.restoreHeadingErrors(listOf(17f))
            assertEquals(-17f, inside.headingBiasDeg, 0.01f)
        }
    }

    /** Strana se ne zna, a sprat nije krajnji: pretpostavka ka odredištu; "Ovde sam" na drugom spratu uči stranu. */
    @Test
    fun unknownTurn_guessesTowardDestination_correctionLearns() {
        val (locator, away) = atStairs("ITC/S", 3, paths = pathsWithoutItc)
        locator.destination = PdrPlace("ITC", 1)
        locator.flights(away, 180f)
        assertEquals(PdrPlace("ITC", 2), locator.place)
        assertEquals(true, locator.lastStairChange!!.guessed)
        // Na IV spratu je samo dno kraka naniže (od 30.11.2026 ITC ima krakove).
        val s4 = stairs.getValue("ITC/S").let { it.nodes[4] ?: it.downNodes.getValue(4) }
        locator.setPosition(PdrPlace("ITC", 4), Offset(s4.x, s4.y))
        // Okret udesno je bio penjanje (3 -> 4).
        assertEquals(1, locator.learnedStairTurns["ITC/S"])
    }

    // AMF po evakuacionom planu prizemlja (teren 05.10.2026: "nije dobra pozicija stepenica na AMF prizemlju").

    /** Magnetski azimut od tačke [from] do [to] putanje stepeništa [key] na spratu [floor]. */
    private fun pathAzimuth(key: String, floor: Int, from: Int, to: Int) =
        stairPath(key, floor).let { magneticAzimuth(it[from], it[to]) }

    /**
     * S1: iz suterena srednjim krakom do podesta (trem ka Kuli), pa bočnim krakom gore u prizemlje - okret ulevo vodi na
     * desni krak, udesno na levi; tačka je na tom kraku.
     */
    @Test
    fun amfS1_fromBasement_turnSideChoosesSideFlight() {
        for ((turnDeg, variant) in listOf(-180f to 0, 180f to 1)) {
            val (locator, _) = atStairNode("AMF-m1-S1")
            assertEquals(listOf(PlaceReason.STEPENICE), locator.flights(pathAzimuth("AMF/S1", -1, 0, 1), turnDeg))
            assertEquals(PdrPlace("AMF", 0), locator.place)
            val side = stairPath("AMF/S1", 0, variant)
            assertTrue("okret $turnDeg°", distanceToSegment(locator.position(), side[2], side[3]) < 0.1)
        }
    }

    /** S1: iz prizemlja niz bočni krak i pravo dalje - u trem ka Kuli (podest), pa u Kulu. */
    @Test
    fun amfS1_fromGroundFloor_downSideFlight_intoKulaPorch() {
        val (locator, _) = atStairNode("AMF-0-S1-D")
        val south = pathAzimuth("AMF/S1", 0, 3, 2)
        var steps = 0
        while (locator.place.buildingId != "KULA") {
            locator.step(south, stepM)
            check(++steps < 60) { "nije stigao u Kulu (na ${locator.place})" }
        }
        assertEquals(PdrPlace("KULA", 0), locator.place)
    }

    /**
     * Teren 12.10.2026 (snimak 180423, 459-483 s): sa kraja hodnika prizemlja koso na levi bočni krak, niz njega, okret na
     * podestu i srednjim krakom u suteren. Levog kraka u grafu nije bilo, a tačka je ivicu hodnik - S1-D (0,5 m) preskočila i
     * išla krakom kao hodnikom - sprat se nije promenio ("graf prepoznaje samo jednu stranu stepenica").
     */
    @Test
    fun amfS1_fromGroundCorridor_leftSideFlightDown_thenMiddleFlight_toBasement() {
        // Tačka je ivicu hodnik - S1-D već preskočila: na vrhu levog kraka.
        val locator = locatorAt("AMF-0-S1-D-KRAK-L")
        val reasons = mutableListOf<PlaceReason>()
        val down = magneticAzimuth(graph.position(node("AMF-0-S1-D-KRAK-L")), graph.position(node("AMF-0-PODEST-S1-D-L")))
        // Na snimku 8 koraka niz krak (kratki koraci na stepenicama).
        repeat(8) { locator.step(down, 0.5f)?.let(reasons::add) }
        // Okret na podestu (180°) i srednjim krakom naniže.
        (1..4).forEach { locator.step(down - 45f * it, 0.5f)?.let(reasons::add) }
        repeat(10) { locator.step(down - 180f, 0.5f)?.let(reasons::add) }
        assertTrue("$reasons", PlaceReason.STEPENICE in reasons)
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Teren 16.10.2026 (a-m1): prizemljem do S1, levom trakom niz levi bočni krak, okret na podestu ulevo i srednjim krakom na -1
     * (azimuti sa snimka, uz ispravku smera tog trenutka -11°). Tačka je išla desnim krakom, a okret na podestu je posle 8 koraka
     * srednjim krakom proglašen povratkom gore: hodnik prizemlja ide istim pravcem kao bočni krak, pa je "prvi let" sa hodom
     * kroz hodnik bio duži od 24 koraka i promena sprata nije priznata ("aplikacija misli da idem opet na prizemlje").
     */
    @Test
    fun amfS1_fromGroundCorridor_downSideFlight_turnOnLanding_middleFlightToBasement() {
        val locator = locatorAt("AMF-0-H250_-10")
        // (magnetski azimut, dužina koraka po vrhu) sa snimka.
        val steps = listOf(
            39f to 0.75f, 44f to 0.75f, 95f to 0.75f, 91f to 0.70f, 90f to 0.75f, 87f to 0.75f, 85f to 0.75f, 86f to 0.75f,
            86f to 0.75f, 86f to 0.75f, 82f to 0.75f, 75f to 0.75f, 76f to 0.75f, 76f to 0.75f, 75f to 0.75f, 71f to 0.75f,
            67f to 0.75f, 64f to 0.75f, 59f to 0.32f, 52f to 0.75f, 46f to 0.75f, 42f to 0.35f, 42f to 0.20f, 45f to 0.25f,
            56f to 0.75f, 57f to 0.75f, 54f to 0.75f, 55f to 0.75f, 60f to 0.75f, 63f to 0.75f, 62f to 0.75f, 58f to 0.75f,
            54f to 0.75f, 53f to 0.75f, 54f to 0.75f, 55f to 0.75f, 56f to 0.75f, 55f to 0.75f, 52f to 0.75f, 47f to 0.75f,
            42f to 0.75f, 32f to 0.75f, 24f to 0.75f, 5f to 0.32f, 340f to 0.75f, 301f to 0.44f, 270f to 0.36f, 248f to 0.75f,
            236f to 0.75f, 233f to 0.75f, 233f to 0.75f, 234f to 0.75f, 236f to 0.75f, 238f to 0.75f, 238f to 0.75f, 240f to 0.75f,
            241f to 0.75f, 241f to 0.24f, 240f to 0.23f, 241f to 0.75f, 240f to 0.75f, 237f to 0.34f, 234f to 0.75f, 236f to 0.75f,
        )
        // Znak stepenica ([StairGait]) tih koraka - silazak čeka na vrhu kraka dok koraci ne liče na stepenice.
        val gait = listOf(
            -1.33f, -0.57f, -0.04f, -0.59f, -0.41f, -0.38f, -0.11f, -0.11f, 0.11f, 0.25f, -0.01f, 0.43f, 0.52f, 0.26f, 0.23f, 0.78f,
            0.28f, 0.06f, 0.62f, 0.41f, 0.81f, 0.06f, 0.07f, -0.17f, -0.62f, 0.40f, 0.23f, 0.44f, 0.29f, -0.10f, 0.60f, 1.25f, 0.75f,
            1.19f, 0.66f, 0.80f, 0.90f, 1.15f, 0.67f, 1.02f, 1.05f, 0.23f, 0.87f, -0.32f, -0.73f, -0.76f, -0.60f, -1.09f, 0.48f, 0.82f,
            0.48f, 0.45f, 0.29f, 0.83f, -0.25f, 0.83f, 0.47f, 0.66f, 0.37f, 0.05f, 0.76f, 0.41f, 0.44f, 0.07f,
        )
        val reasons = steps.zip(gait).mapIndexedNotNull { i, (step, score) ->
            locator.step(step.first - 11f, step.second, timeNs = i * 600_000_000L, stairScore = score)
        }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("AMF", -1), locator.place)
    }

    /**
     * Teren 20.10.2026 uveče (hod-20261020-183111, 761-772 s): trakom niz desni bočni krak ka tremu. Znak stepenica je na
     * krakovima AMF S1 nizak (0-0,5), pa je tačka na vrhu kraka čekala 11 koraka ("kasnili koraci na stepenicama"). Tačka je
     * već na vrhu kraka (bez podesta sprata pred njim) - silazi od prvog koraka niz krak.
     */
    @Test
    fun amfS1_downSideFlight_lowStairScore_pointMovesFromFirstStep() {
        val locator = locatorAt("AMF-0-S1-D-DESNO")
        val top = graph.position(node("AMF-0-S1-D-KRAK"))
        val down = magneticAzimuth(top, graph.position(node("AMF-0-PODEST-S1-D")))
        // Trakom do vrha kraka (3,6 m), pa 3 koraka niz krak; znak kao na snimku.
        repeat(8) { locator.step(down, 0.75f, stairScore = 0.2f) }
        val pos = locator.position()
        val side = stairPath("AMF/S1", 0, 0)
        assertTrue("na kraku", distanceToSegment(pos, side[3], side[2]) < 0.1)
        assertTrue("niz krak ${distance(pos, top)} m", distance(pos, top) > 0.4)
    }

    /**
     * Teren 27.10.2026 (hod-20261027-111325, 307-331 s, a-s1top): iz suterena srednjim krakom S1, okret ulevo na međupodestu i
     * desnim bočnim krakom u prizemlje. Dva koraka ka tremu (64°, 55°) i korak već u okretu (25°) su bili hod pravo dalje, pa
     * izlazak na vrata trema; okret na vratima se merio od 25° i za 8 koraka nije stigao do 135° - tačka je ostala na vratima
     * trema, sprat nije promenjen ("neuspeli prelazak sprata"). Azimuti i dužine sa snimka; na telefonu je krak bio pređen
     * korakom ranije nego u replay-u (ovde: od čvora S1).
     */
    @Test
    fun amfS1_fromBasement_twoStepsTowardPorchThenGradualTurn_upToGroundFloor() {
        val azimuths = listOf(
            63.8, 59.5, 62.6, 63.7, 64.3, 71.0, 77.3, 77.6, 77.2, 75.0, 74.1, 72.4, 66.6, 63.8, 63.6, 55.0, 25.2, 3.6, 345.0, 333.4,
            308.4, 286.4, 282.3, 284.6, 282.8, 276.5, 273.4, 269.5, 256.6, 248.5, 243.6, 242.4, 241.1, 238.6, 246.9, 252.4,
        ).map { it.toFloat() }
        val lengths = listOf(
            0.39f, 0.81f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.56f, 0.83f,
            0.60f, 0.76f, 0.22f, 0.39f, 0.69f, 0.75f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f, 0.83f,
            0.83f, 0.83f,
        )
        val locator = locatorAt("AMF-m1-S1").apply { restoreBias(-20.413982f, -1.4156921f) }
        val reasons = azimuths.indices.mapNotNull { i -> locator.step(azimuths[i], lengths[i]) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 24.11.2026 (hod-20261124-151120, 286-314 s, Biblioteka -> F 006): iz suterena srednjim krakom S1, na međupodestu okret
     * udesno i bočnim krakom u prizemlje. Kompas je na kraku klizio 45° (187 -> 138°) - to je bio "okret na međupodestu", pa izlazak
     * u prolaz ka Kuli dok se korisnik još penjao (znak 0,3-0,9); sprat nije promenjen. Bez znaka stepenica - u trem, kao ranije.
     */
    @Test
    fun amfS1_fromBasement_compassDriftsOnFlight_stairGait_staysOnFlight_upToGroundFloor() {
        val recorded = timedSteps(
            """
            233|0.82|0.26|287.38 221|0.82|-0.21|287.64 206|0.82|-0.56|287.89 211|0.82|-0.71|288.31 206|0.82|-0.37|288.90
            202|0.82|-0.51|289.45 194|0.82|0.14|290.02 187|0.82|0.14|290.60 187|0.82|0.32|291.17 187|0.82|0.28|291.73
            188|0.82|-0.04|292.30 182|0.82|0.23|292.85 173|0.82|0.21|293.44 166|0.82|0.07|294.09 160|0.82|0.51|294.58
            153|0.82|0.24|295.14 142|0.82|0.32|295.83 137|0.82|0.51|296.40 138|0.82|0.79|297.00 138|0.82|0.34|297.65
            139|0.82|0.73|298.24 144|0.82|0.77|298.89 147|0.82|0.57|299.49 146|0.82|0.87|300.15 137|0.82|0.57|300.79
            140|0.82|0.84|301.47 143|0.82|0.78|302.09 158|0.82|0.92|302.84 184|0.82|0.17|303.68 218|0.82|-0.90|304.33
            256|0.82|0.37|305.03 280|0.82|-0.87|305.66 296|0.82|0.17|306.36 311|0.82|0.08|307.05 319|0.82|0.10|307.72
            319|0.82|0.63|308.37 317|0.82|0.28|309.04 328|0.82|0.27|309.79 332|0.82|0.69|310.51 331|0.82|1.12|311.16
            328|0.82|0.53|311.83 337|0.82|0.48|312.53 341|0.82|0.93|313.21 339|0.82|0.28|314.00
            """,
        )
        val locator = PdrLocator(graph, campus, declination, stairPaths, openAreas, spiralPaths).apply {
            setPosition(PdrPlace("AMF", -1), Offset(0.29780754f, 0.5705616f), measure = false)
            destination = PdrPlace("F", 0)
        }
        val reasons = recorded.mapNotNull { locator.walk("AMF", it) }
        assertEquals("$reasons", listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /** S1: iz suterena srednjim krakom i pravo dalje - takođe u trem ka Kuli. */
    @Test
    fun amfS1_fromBasement_upMiddleFlight_intoKulaPorch() {
        val (locator, _) = atStairNode("AMF-m1-S1")
        val south = pathAzimuth("AMF/S1", -1, 0, 1)
        var steps = 0
        while (locator.place.buildingId != "KULA") {
            check(locator.step(south, stepM) != PlaceReason.STEPENICE) { "promena sprata umesto trema" }
            check(++steps < 60) { "nije stigao u Kulu (na ${locator.place})" }
        }
    }

    /**
     * Teren 10.10.2026 (ulazak kroz glavni ulaz AMF-a, -1): hodnikom do S1 i srednjim krakom na podest, nekoliko koraka
     * dalje (trem ka Kuli), pa okret nazad i bočnim krakom gore. Tačka je preletela krak kao hodnik, otišla trem u Kulu i
     * vratila se na -1 - sada je međupodest deo oba nivoa: povratak iz trema je okret na podestu, gore u prizemlje.
     */
    @Test
    fun amfS1_fromBasementCorridor_intoPorchAndBack_upToGroundFloor() {
        // Čvor naspram vrata Biblioteke, 3,4 m bliže S1 nego do 19.10.2026 (vrata pomerena) - 4 koraka manje.
        val locator = locatorAt("AMF-m1-H257_154")
        val south = pathAzimuth("AMF/S1", -1, 0, 1)
        val reasons = mutableListOf<PlaceReason>()
        repeat(24) { locator.step(south, stepM)?.let(reasons::add) }
        assertEquals(PdrPlace("AMF", -1), locator.place)
        val back = (1..4).map { south - 45f * it } + List(16) { south - 180f }
        back.forEach { locator.step(it, stepM)?.let(reasons::add) }
        assertTrue("$reasons", PlaceReason.STEPENICE in reasons && PlaceReason.PROLAZ !in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /**
     * Teren 13.10.2026 (hod-20261013-095045, 94-121 s): hodnikom suterena do S1, srednjim krakom na podest, korak-dva ka
     * tremu i odmah okret (~180°) na desni bočni krak u prizemlje - u trem nije ni ušao. Tačka je stajala na vratima trema,
     * map-matching ju je vratio niz srednji krak na -1 (na telefonu i lažan izlazak napolje kroz glavni ulaz).
     */
    @Test
    fun amfS1_fromBasement_upMiddleFlight_turnAtPorchDoor_upToGroundFloor() {
        val azimuths = listOf(
            75.5, 75.2, 73.6, 75.5, 73.1, 71.2, 71.0, 71.0, 71.9, 71.7, 68.8, 66.8, 65.1, 64.7, 67.8, 69.6, 64.7, 62.6, 64.9,
            65.3, 64.6, 64.2, 61.3, 59.5, 62.1, 62.7, 62.7, 62.3, 60.7, 51.9, 29.1, 357.8, 324.3, 300.4, 278.8, 271.2, 265.0,
            258.2, 252.4, 248.7, 242.5, 238.1, 238.2, 239.1, 244.2, 246.9, 246.9, 249.0,
        )
        val locator = locatorAt("AMF-m1-H257_60")
        locator.restoreBias(-8.9f)
        val reasons = azimuths.mapNotNull { locator.step(it.toFloat(), 0.75f) }
        assertTrue("$reasons", PlaceReason.STEPENICE in reasons && PlaceReason.PROLAZ !in reasons)
        assertEquals(PdrPlace("AMF", 0), locator.place)
    }

    /** S2: pravo stepenište (dva kraka u nizu, bez okreta) - iz prizemlja niz oba kraka u suteren, pa u hodnik. */
    @Test
    fun amfS2_straight_fromGroundFloor_downToBasement() {
        val (locator, _) = atStairNode("AMF-0-S2-D")
        val down = pathAzimuth("AMF/S2", 0, 3, 0)
        val reasons = List(30) { locator.step(down, stepM) }.filterNotNull()  // 2 kraka po 12 + 3 dalje
        assertEquals(listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("AMF", -1), locator.place)
        assertEquals(StairChange("AMF/S2", "AMF", 0, -1, turn = 0, guessed = false), locator.lastStairChange)
        assertNotNull("sišao sa stepeništa na graf", locator.match)
    }

    // Lift: prepoznata vožnja ([LiftRide]) menja sprat po pomeraju; pitanje samo kad broj spratova nije siguran.

    private val sec = 1_000_000_000L

    /** Visina sprata kao u [PdrLocator] (NTP, teren 08.10.2026). */
    private val floorM = 3.75

    private fun ride(floors: Double) = LiftRide(0, 8 * sec, floors * floorM)

    /**
     * Korisnik je iz hodnika ispred lifta [liftId] ušao u lift. Tačka od 12.10.2026 ne ulazi u granu lifta (kao u salu) -
     * ostaje u hodniku ispred njega, a vožnja se pripisuje najbližem liftu.
     */
    private fun atLift(liftId: String): PdrLocator {
        val lift = graph.position(node(liftId))
        // Dvojni lift NTP L1 ima izlaz ispred obe kabine i u sredini - prilaz kroz najbliži (sredina).
        val exit = graph.neighbors(liftId).map { it.first }
            .filter { it.buildingId == node(liftId).buildingId && it.floor == node(liftId).floor }
            .minBy { distance(graph.position(it), lift) }
        val front = graph.position(exit)
        val locator = locatorAt(exit.id)
        val azimuth = magneticAzimuth(front, lift)
        val steps = (distance(locator.position(), lift) / stepM).toInt().coerceAtLeast(1)
        for (i in steps - 1 downTo 0) locator.step(azimuth, stepM, timeNs = -i * 600_000_000L)
        assertTrue("ispred lifta", distance(locator.position(), lift) <= distance(front, lift) + 1.0)
        return locator
    }

    /** Azimut od lifta ka hodniku ispred njega. */
    private fun outOfLift(liftId: String) = magneticAzimuth(graph.position(node(liftId)), graph.position(inner(liftId)))

    @Test
    fun lift_rideUp_movesToMeasuredFloor() {
        val locator = atLift("NB-0-L")
        val outcome = locator.liftRide(ride(3.1))
        assertEquals(LiftOutcome.Moved(LiftChange("NB", 0, 3)), outcome)
        assertEquals(PdrPlace("NB", 3), locator.place)
        assertNull(locator.liftPrompt)
        assertNotNull("na grafu novog sprata", locator.match)
        assertTrue(distance(locator.position(), graph.position(node("NB-3-L"))) < 0.5)
    }

    /** Teren 08.10.2026: NTP II -> P liftom L2 (7,5 m), I -> P liftom L1 (3,5 m). */
    @Test
    fun lift_rideDown_ntp() {
        val fromSecond = atLift("NTP-2-L2")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 2, 0)), fromSecond.liftRide(LiftRide(0, 8 * sec, -7.5)))
        val fromFirst = atLift("NTP-1-L1A")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 1, 0)), fromFirst.liftRide(LiftRide(0, 6 * sec, -3.5)))
        assertEquals(PdrPlace("NTP", 0), fromFirst.place)
    }

    /**
     * Teren 12.10.2026, NTP III posle vožnje P -> III: iz L1 se izlazi gore u gornji hodnik, pa levo ka glavnom hodniku i
     * niz njega. Tačka je bila vezana za koso postavljen lift (18 koraka na liftu), pa je prešla u granu toaleta pored njega.
     */
    @Test
    fun ntpLiftExit_upThenLeftIntoMainCorridor() {
        val locator = atLift("NTP-0-L1A")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 0, 3)), locator.liftRide(LiftRide(0, 9 * sec, 11.0)))
        val lift = graph.position(node("NTP-3-L1A"))
        val exit = graph.position(node("NTP-3-U513"))
        val corner = graph.position(node("NTP-3-M595"))
        val main = graph.position(node("NTP-3-M736"))
        repeat(3) { locator.step(magneticAzimuth(lift, exit), stepM) }
        repeat(5) { locator.step(magneticAzimuth(exit, corner), stepM) }
        repeat(5) { locator.step(magneticAzimuth(corner, main), stepM) }
        assertTrue("u glavnom hodniku", distance(locator.position(), main) < 1.5)
    }

    /**
     * Teren 12.10.2026, NTP III: "Ovde sam" tik pored S1 (na kraju glavnog hodnika), pa hodnikom niz hodnik, okret i nazad.
     * Koraci su bili 70-100° od kraka naniže, a tačka je išla krakom i posle okreta "sišla" na II. Azimuti sa snimka
     * (hod-20261012-120310, 1116-1145 s).
     */
    @Test
    fun ntpBesideS1_walkingDownCorridorAndBack_staysOnFloor() {
        val azimuths = listOf(
            11.6, 5.8, 45.2, 58.7, 65.6, 66.2, 67.3, 68.6, 69.2, 68.1, 67.7, 71.3, 73.1, 73.3, 71.7, 67.4, 65.5, 63.1, 57.4,
            44.5, 330.1, 290.4, 263.3, 257.0, 255.9, 258.8, 259.6, 257.5, 258.1, 258.8, 257.3, 252.6, 254.7, 261.9, 265.2,
        )
        val locator = locatorAt("NTP-3-M450")
        val reasons = azimuths.mapNotNull { locator.step(it.toFloat(), stepM) }
        assertTrue("$reasons", PlaceReason.STEPENICE !in reasons)
        assertEquals(PdrPlace("NTP", 3), locator.place)
    }

    /**
     * Teren 13.10.2026 (hod-20261013-101142, 172-214 s; i 12.10. uveče): NTP III -> II stepeništem S1, pa sa podesta II
     * sprata ~8 koraka na jug pored dna sledećeg kraka naniže i istočno ka L1. Pravac sledećeg kraka je istok - tačka je
     * posle 3 koraka opet ušla na njega ("nije otišao na L1, nego je krenuo na stepenice").
     */
    @Test
    fun ntpS1_downOneFloor_thenPastNextFlightTowardLift_staysOnFloor() {
        val azimuths = listOf(
            189.2, 186.2, 173.0, 158.6, 146.0, 137.7, 135.0, 145.0, 169.3, 192.1, 237.8, 270.1, 293.9, 317.7, 323.4, 325.9,
            327.4, 329.2, 330.7, 328.7, 325.7, 324.1, 323.5, 319.9, 314.7, 315.9, 318.5, 318.3, 311.4, 286.3, 253.5, 223.8,
            193.5, 177.6, 157.1, 149.6, 145.1, 144.9, 146.0, 146.0, 138.5, 130.5, 130.3, 134.7, 135.0, 138.3, 141.3, 134.3,
            123.6, 113.6, 96.0, 76.9, 62.5, 50.0, 47.2, 47.3, 44.7, 37.7, 29.0, 8.0, 353.9, 341.2, 334.7, 335.1, 340.2, 350.6,
        )
        val locator = locatorAt("NTP-3-U513")
        locator.restoreBias(-12.2f)
        val reasons = azimuths.mapNotNull { locator.step(it.toFloat(), 0.75f) }
        assertEquals(listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NTP", 2), locator.place)
        assertNotNull("na grafu sprata, ne na stepeništu", locator.match)
    }

    /**
     * Teren 16.10.2026 (n-turnoff, azimuti sa snimka, ispravka smera tog trenutka -16,3°): S1 III -> II, pa sa dna kraka pravo
     * nadole u hodnik i ka L1. S1-D je imao izlaz samo nazad ka M450, pa je tačka stajala na stepeništu ("opet se zaglavio na
     * stepenicama, možda treba prilagoditi graf") - stepenište je dole otvoreno - sa S1-D koso pred L1 (U513).
     */
    @Test
    fun ntpS1_downOneFloor_thenStraightIntoLiftCorridor_reachesLift() {
        val azimuths = listOf(
            348.2, 357.3, 8.6, 359.3, 345.9, 335.4, 330.7, 329.9, 327.3, 327.0, 329.1, 330.3, 333.6, 334.4, 334.8, 333.5, 329.1,
            317.9, 310.7, 303.2, 282.6, 264.0, 239.5, 214.3, 191.3, 168.3, 157.7, 155.4, 155.4, 157.4, 159.5, 160.1, 158.4,
            156.3, 156.2, 155.0, 156.1, 157.6, 156.6, 151.7, 139.7, 110.5, 83.9, 59.7, 53.1, 50.0, 49.5, 48.4, 41.9, 29.0, 8.1,
        )
        val locator = locatorAt("NTP-3-M450")
        locator.restoreBias(-16.3f)
        val reasons = azimuths.mapNotNull { locator.step(it.toFloat(), 0.75f) }
        assertEquals(listOf(PlaceReason.STEPENICE), reasons)
        assertEquals(PdrPlace("NTP", 2), locator.place)
        val lift = graph.position(node("NTP-2-U513"))
        assertTrue("tačka ${locator.position()} ${locator.match?.point} daleko od L1 $lift", distance(locator.position(), lift) < 3.0)
    }

    /**
     * Teren 13.10.2026, NTP V -> P liftom L2: −20,3 m = 5,4 sprata (duge vožnje mere malo više). Niže od P lift ne ide ->
     * P, bez pitanja. Preko pola sprata dalje od poslednjeg sprata i dalje pita ([lift_beyondLiftFloors_asks]).
     */
    @Test
    fun lift_beyondLastFloorByLessThanHalf_movesToLastFloor() {
        val locator = atLift("NTP-5-L2")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 5, 0)), locator.liftRide(LiftRide(0, 17 * sec, -20.3)))
        assertEquals(PdrPlace("NTP", 0), locator.place)
    }

    /** Teren 19.10.2026, NTP L1: P -> V +21,0 m i V -> P −20,9 m (5,6 sprata) - oba puta pitanje, iako lift dalje ne ide. */
    @Test
    fun lift_longRideOverMeasured_movesToLastFloor() {
        val up = atLift("NTP-0-L1A")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 0, 5)), up.liftRide(LiftRide(0, 17 * sec, 21.0)))
        val down = atLift("NTP-5-L1A")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 5, 0)), down.liftRide(LiftRide(0, 17 * sec, -20.95)))
    }

    /** Stajanje na IV usput (08.10.2026, V -> III): dve vožnje po jedan sprat. */
    @Test
    fun lift_stopOnTheWay_twoRides() {
        val locator = atLift("NTP-5-L1A")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 5, 4)), locator.liftRide(LiftRide(0, 6 * sec, -3.6)))
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 4, 3)), locator.liftRide(LiftRide(28 * sec, 34 * sec, -3.6)))
        assertEquals(PdrPlace("NTP", 3), locator.place)
    }

    @Test
    fun lift_uncertainFloors_asks_stepsAfterExitRepeatedOnChosenFloor() {
        val locator = atLift("NB-0-L")
        val outcome = locator.liftRide(ride(2.6))
        assertTrue(outcome is LiftOutcome.Ask)
        val prompt = locator.liftPrompt!!
        assertEquals("NB-0-L", prompt.lift.id)
        assertEquals(0, prompt.fromFloor)
        // Lift NB ide -1 ... IV (na V sprat ne), bez sprata na kome je; predlog je najbliži izmerenom.
        assertEquals(listOf(4, 3, 2, 1, -1), prompt.floors)
        assertEquals(3, prompt.suggested)
        // Izašao iz lifta i hodao pre odgovora (telefon u džepu): 3 koraka ka hodniku.
        val out = outOfLift("NB-0-L")
        repeat(3) { locator.step(out, stepM, timeNs = (20 + it) * sec) }
        assertEquals("dok čeka odgovor, tačka ostaje na spratu", PdrPlace("NB", 0), locator.place)
        assertNull("dok pitanje čeka, nova vožnja se ne obrađuje", locator.liftRide(ride(1.0)))
        assertEquals(PlaceReason.LIFT, locator.selectLiftFloor(3))
        assertEquals(PdrPlace("NB", 3), locator.place)
        assertNull(locator.liftPrompt)
        // Ista 3 koraka od lifta na III spratu (lift je na istom mestu na svakom spratu).
        val walked = distance(locator.position(), graph.position(node("NB-3-L")))
        assertTrue("od lifta ${"%.1f".format(walked)} m", walked in 1.5..2.6)
    }

    @Test
    fun lift_beyondLiftFloors_asks() {
        // NB lift ne ide na V sprat.
        val locator = atLift("NB-0-L")
        val outcome = locator.liftRide(ride(5.0)) as LiftOutcome.Ask
        assertEquals(4, outcome.prompt.suggested)
        assertEquals(PdrPlace("NB", 0), locator.place)
    }

    /** Teren 08.10.2026, V -> III u džepu: stavljanje u džep je napravilo 8 lažnih koraka, tačka ~6-10 m od lifta. */
    @Test
    fun lift_pointWalkedAwayByPocketSteps_stillRidesThatLift() {
        val locator = atLift("NB-0-L")
        val out = outOfLift("NB-0-L")
        repeat(8) { locator.step(out, stepM, timeNs = it * 300_000_000L) }
        assertTrue(distance(locator.position(), graph.position(node("NB-0-L"))) > 3.0)
        assertEquals(LiftOutcome.Moved(LiftChange("NB", 0, 2)), locator.liftRide(ride(2.0)))
        assertTrue(distance(locator.position(), graph.position(node("NB-2-L"))) < 0.5)
    }

    /**
     * Teren 17.11.2026 (NTP L1 I -> P u ruci, okretao se u kabini): labava vožnja ([LiftRide.relaxed]) važi samo tik uz lift - tada
     * je tačka stajala na čvoru lifta; dalje od lifta (lažni koraci) se ne prihvata, a sigurna vožnja i tada važi.
     */
    @Test
    fun lift_relaxedRide_onlyRightAtLift() {
        val near = atLift("NTP-1-L1A")
        assertEquals(LiftOutcome.Moved(LiftChange("NTP", 1, 0)), near.liftRide(LiftRide(0, 6 * sec, -3.3, relaxed = true)))
        val away = atLift("NB-0-L")
        val out = outOfLift("NB-0-L")
        repeat(8) { away.step(out, stepM, timeNs = it * 300_000_000L) }
        assertTrue(distance(away.position(), graph.position(node("NB-0-L"))) > 4.0)
        assertNull(away.liftRide(LiftRide(0, 8 * sec, 2 * floorM, relaxed = true)))
        assertEquals(PdrPlace("NB", 0), away.place)
        assertEquals(LiftOutcome.Moved(LiftChange("NB", 0, 2)), away.liftRide(ride(2.0)))
    }

    @Test
    fun lift_farFromLiftOrOutside_ignored() {
        // Kraj hodnika ka Kuli je daleko od lifta.
        val atEntrance = locatorAt("NB-0-PROLAZ")
        assertNull(atEntrance.liftRide(ride(2.0)))
        assertEquals(PdrPlace("NB", 0), atEntrance.place)
        assertNull(outdoorLocator().liftRide(ride(2.0)))
        // AMF nema lift.
        assertNull(locatorAt("AMF-0-S1-D").liftRide(ride(1.0)))
    }

    @Test
    fun lift_manualPosition_clearsPrompt() {
        val locator = atLift("NB-0-L")
        locator.liftRide(ride(2.5))
        assertNotNull(locator.liftPrompt)
        val there = node("NB-2-L")
        locator.setPosition(PdrPlace("NB", 2), Offset(there.x, there.y))
        assertNull(locator.liftPrompt)
        assertNull(locator.selectLiftFloor(3))
        assertEquals(PdrPlace("NB", 2), locator.place)
    }

    @Test
    fun lift_dismissed_nextRideHandled() {
        val locator = atLift("NB-0-L")
        locator.liftRide(ride(2.5))
        locator.dismissLift()
        assertNull(locator.liftPrompt)
        assertEquals(PdrPlace("NB", 0), locator.place)
        assertEquals(LiftOutcome.Moved(LiftChange("NB", 0, 1)), locator.liftRide(ride(1.0)))
    }

    @Test
    fun lift_kulaAndNtp_floorsOfThatLift() {
        assertEquals(LiftOutcome.Moved(LiftChange("KULA", 0, 9)), atLift("KULA-0-L").liftRide(ride(9.1)))
        assertEquals(listOf(5, 4, 3, 2, 1), (atLift("NTP-0-L2").liftRide(ride(1.5)) as LiftOutcome.Ask).prompt.floors)
    }
}
