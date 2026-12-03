package com.example.ftnnavigation.campus

import com.example.ftnnavigation.graph.AmfPlan
import com.example.ftnnavigation.graph.BuildingGraph
import com.example.ftnnavigation.graph.INDOOR_BUILDINGS
import com.example.ftnnavigation.graph.IndoorPlan
import com.example.ftnnavigation.graph.KulaPlan
import com.example.ftnnavigation.graph.DggPlan
import com.example.ftnnavigation.graph.ItcPlan
import com.example.ftnnavigation.graph.MiPlan
import com.example.ftnnavigation.graph.NbPlan
import com.example.ftnnavigation.graph.NodeType
import com.example.ftnnavigation.graph.NtpPlan
import com.example.ftnnavigation.graph.PointM
import com.example.ftnnavigation.graph.RoutingProfile
import com.example.ftnnavigation.schedule.ScheduleData
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.hypot

/** Graf kampusa iz pravog assets/campus.json, spojen sa grafovima NB-a i NTP-a kao u aplikaciji. */
class CampusGraphTest {

    private val campus = CampusData.parse(File("src/main/assets/campus.json").readText())

    private val plans = INDOOR_BUILDINGS.associate { it.buildingId to IndoorPlan.parse(File("src/main/assets/${it.asset}").readText()) }

    private val nb = plans.getValue(NbPlan.BUILDING_ID)

    private val ntp = plans.getValue(NtpPlan.BUILDING_ID)

    private val graph = seedGraph(campus, plans.values.toList()).let { (nodes, edges) -> BuildingGraph(nodes, edges, campus.placements()) }

    private fun distance(a: PointM, b: PointM) = hypot(a.x - b.x, a.y - b.y)

    private fun position(id: String) = graph.position(graph.node(id)!!)

    private fun buildingNode(id: String) = campus.building(id)!!.nodeId

    @Test
    fun everyNodeReachableFromMainEntrance() {
        graph.nodes.forEach { assertNotNull(it.id, graph.route(NbPlan.ENTRANCE_ID, it.id)) }
    }

    @Test
    fun everyBuildingHasNode() {
        assertEquals(8, campus.named(BuildingCategory.FTN).size)
        campus.namedBuildings.forEach { assertNotNull(it.id, graph.node(it.nodeId)) }
    }

    /** Pop-up na mapi: svaka zgrada i služba sa nazivom ima opis, i nema opisa za nepostojeći id. */
    @Test
    fun everyNamedBuildingHasInfo() {
        assertEquals(campus.namedBuildings.map { it.id }.toSet(), BUILDING_INFO.keys)
    }

    /** Menza, zdravstvena zaštita i službe u domu "Slobodan Bajić": svaka sa svojim ulazom, spolja. */
    @Test
    fun studentServices_reachableOutdoors() {
        val services = campus.named(BuildingCategory.SLUZBA)
        assertEquals(setOf("MENZA", "ZZZS", "SMESTAJ", "ISHRANA", "POSTA"), services.map { it.id }.toSet())
        for (service in services) {
            val route = checkNotNull(graph.route(NbPlan.ENTRANCE_ID, service.nodeId))
            assertTrue(service.id, route.nodes.any { it.type == NodeType.STAZA })
            assertEquals("K-U-${service.id}-1", route.nodes[route.nodes.size - 2].id)
        }
        // Službe u domu nemaju svoj obris - dom se crta jednom, sa dvorištem.
        assertTrue(campus.building("SMESTAJ")!!.outline.isEmpty())
        val dorm = campus.buildings.single { it.name == null && it.category == BuildingCategory.SLUZBA }
        assertEquals(1, dorm.holes.size)
        // Unutrašnji prstenovi NTP-a u OSM-u nisu dvorišta.
        assertTrue(campus.building("NTP")!!.holes.isEmpty())
    }

    /** Smeštaj plana u OSM obris: glavni ulaz sa plana pada na OSM ulaz, prolaz ka Kuli na spojni deo. */
    @Test
    fun nbPlan_alignedWithOsm() {
        assertTrue(distance(position(NbPlan.ENTRANCE_ID), position("K-U-NB-1")) < 2.0)
        assertTrue(distance(position(NbPlan.PASSAGE_ID), position("K-P-NB-KULA")) < 8.0)
        assertTrue(distance(position(NbPlan.AMF_PASSAGE_ID), position("K-P-AMF-NB")) < 8.0)
        // Zgrada je 63,4 m duga; plan (sa prolazom i marginama) je 76 m.
        assertEquals(76.0, graph.placement(NbPlan.BUILDING_ID).scale.widthM.toDouble(), 1.5)
    }

    /**
     * Amfiteatri -> F-blok: spojnim prolazom iz prizemlja, bez izlaska napolje. (Iz NB-a je od 30.09.2026
     * kraće spolja: unutra se ide kroz Kulu i trem, jer prolaz iz NB-a vodi samo do zadnjih vrata
     * amfiteatara, a stepenice naviše sa njegovog kraja nisu povezane.)
     */
    @Test
    fun amfToFBlock_goesIndoors() {
        val route = checkNotNull(graph.route(graph.room("AR0")!!.id, buildingNode("F")))
        assertTrue("K-P-AMF-F" in route.nodes.map { it.id })
        assertFalse(route.nodes.any { it.type == NodeType.STAZA })
    }

    /** Nastavni blok -> Mašinski institut: napolje kroz glavni ulaz, pa stazama. */
    @Test
    fun nbToMechanicalInstitute_goesOutside() {
        val route = checkNotNull(graph.route(NbPlan.ENTRANCE_ID, buildingNode("MI")))
        assertTrue(route.nodes.any { it.type == NodeType.STAZA })
        val straight = distance(position(NbPlan.ENTRANCE_ID), position(buildingNode("MI")))
        assertTrue("${route.lengthM} m", route.lengthM in straight..straight * 2.5)
        assertEquals(route.lengthM / 1.3, route.durationSec, 1e-6)
    }

    /**
     * Teren 26.11.2026 (snimak ekrana, ispred NB-a -> Biblioteka): ruta je išla spolja do glavnog ulaza Kule, pa kroz Kulu i trem.
     * Korisnik: uobičajeni su ulazi NB-a i AMF-a, ulaz Kule "samo ako se baš ide do prostorije u Kuli". Sa staze ispred ulaza Kule do
     * kancelarije u Kuli i dalje kroz njega.
     */
    @Test
    fun kulaEntrance_onlyForKula() {
        val types = setOf(NodeType.STAZA, NodeType.ULAZ)
        // Mesto korisnika pri izboru odredišta (GPS iz replay-a snimka 20261126-155549), metri kampusa.
        fun toLibrary(profile: RoutingProfile) = checkNotNull(
            graph.routeFrom(
                CAMPUS_ID, 0, (394.4 / campus.widthM).toFloat(), (95.3 / campus.heightM).toFloat(), graph.room("Biblioteka")!!.id, profile,
                startTypes = types,
            ),
        )
        // Bez kazne - ruta sa snimka ekrana.
        assertTrue("K-U-KULA-1" in toLibrary(RoutingProfile(uncommonEntranceBuildings = emptySet())).nodes.map { it.id })
        val ids = toLibrary(RoutingProfile()).nodes.map { it.id }
        assertFalse(ids.toString(), "K-U-KULA-1" in ids)
        assertTrue(ids.toString(), ids.any { it.startsWith("K-U-NB") || it.startsWith("K-U-AMF") })

        val outside = graph.edges.filter { it.fromId == "K-U-KULA-1" || it.toId == "K-U-KULA-1" }
            .map { if (it.fromId == "K-U-KULA-1") it.toId else it.fromId }
            .first { graph.node(it)!!.type == NodeType.STAZA }
        val toKula = checkNotNull(graph.route(outside, graph.room("Kula 101")!!.id))
        assertTrue(toKula.nodes.map { it.id }.toString(), toKula.nodes.any { it.id == "K-U-KULA-1" })
    }

    /** Ručne dijagonale "romba" staza severozapadno od ITC-a (teren 29.10.2026): suprotna temena pravom linijom, preko ukrštanja. */
    @Test
    fun extraPathsNearItc_crossDiamond() {
        for ((a, b) in listOf("K-2317759579" to "K-2317759548", "K-2317759554" to "K-2317759571")) {
            val route = checkNotNull(graph.route(a, b))
            assertEquals(listOf(a, "K-R1", b), route.nodes.map { it.id })
            assertEquals(distance(position(a), position(b)), route.lengthM, 0.2)
        }
    }

    @Test
    fun buildingOfRoom_rules() {
        mapOf(
            "NTP-307" to "NTP", "NTP-A" to "NTP", "MI B4-3" to "MI", "MI Đ3-1" to "MI", "F 315" to "F",
            "A2" to "AMF", "INT 1" to "AMF", "AH4A" to "NB", "AH-CRT" to "NB", "L1" to "AMF", "L1 (RC)" to "NB",
            "L4 (RC)" to "NB", "108A" to "NB", "312" to "NB", "ITC04" to "ITC", "ITCA1" to "ITC", "ITCS-RC" to "ITC",
            "F-208" to "F", "LG 005" to "DGG", "LG 107" to "DGG", "Scen-LAB" to "AMF", "O12" to "NB",
            "GRID-1" to "AMF", "Fizika" to "F", "Hemija" to "MI", "Hemija 2" to "MI", "AR0" to "AMF", "AR6" to "AMF",
        ).forEach { (room, building) -> assertEquals(room, building, buildingOfRoom(room)) }
        listOf("MF-27", "MF-Sala 1").forEach {
            assertNull(it, buildingOfRoom(it))
            assertEquals("Medicinski fakultet", offCampusPlaceOf(it))
        }
        assertNull(offCampusPlaceOf("F 315"))
    }

    /** GRID-1 je ucrtan u suterenu Amfiteatara, odmah iza svog ulaza sa zapada (K-U-AMF-2). */
    @Test
    fun gridRoom_nextToOwnEntrance() {
        val target = checkNotNull(resolveTarget("GRID-1", graph, campus))
        assertFalse(target.approximate)
        assertEquals("AMF", target.node.buildingId)
        assertEquals(-1, target.node.floor)
        val route = checkNotNull(graph.route("K-U-AMF-2", target.node.id))
        assertTrue("${route.lengthM} m", route.lengthM < 15)
        assertNull(graph.node("K-Z-GRID"))
    }

    /** Sale podrazumevanog rasporeda (SIIT, 4. godina, grupa 3): ucrtane ili bar do zgrade. */
    @Test
    fun defaultScheduleRooms_resolve() {
        val ntp = checkNotNull(resolveTarget("NTP-001", graph, campus))
        assertFalse(ntp.approximate)
        assertEquals("NTP", ntp.building?.id)
        assertEquals(NodeType.PROSTORIJA, ntp.node.type)
        val lab = checkNotNull(resolveTarget("L4 (RC)", graph, campus))
        assertFalse(lab.approximate)
        assertEquals(NodeType.PROSTORIJA, lab.node.type)
        listOf("F 315", "NTP-A", "A2", "NTP-307", "L6 (RC)", "F 318")
            .forEach { assertNotNull(it, resolveTarget(it, graph, campus)) }
        // MI ima plan od 03.10.2026, ITC od 09.10., DGG od 10.11. - "do zgrade" je glavni ulaz; zgrada bez plana (sada samo
        // službe) je jedan čvor K-Z-...
        assertEquals(MiPlan.ENTRANCE_ID, resolveTarget("Mašinski institut", graph, campus)?.node?.id)
        assertEquals(ItcPlan.ENTRANCE_ID, resolveTarget("Istraživačko-tehnološki centar", graph, campus)?.node?.id)
        assertEquals(DggPlan.ENTRANCE_ID, resolveTarget("Departman za građevinarstvo i geodeziju", graph, campus)?.node?.id)
        assertEquals("K-Z-MENZA", resolveTarget("Menza", graph, campus)?.node?.id)
    }

    /**
     * Teren 03.11.2026 (NTP): odredište je zgrada u kojoj je korisnik -> najbliži izlaz. Izlazi NTP-a su svi ulazi vezani za kampus;
     * iz predvorja "ULAZ - FTN" (ka Fruškogorskoj) najbliži nije glavni ulaz. Zgrada izabrana po nazivu je [RouteTarget.isBuilding],
     * sala koja nije ucrtana (ruta do njene zgrade) nije.
     */
    @Test
    fun buildingExits_nearestFromInside() {
        val exits = buildingExits(graph, "NTP").map { it.id }.toSet()
        // Bez zapadnog kraja PASAŽ-a (teren 07.11.2026, [NtpGraphTest.nearestExit_fromLiftL1_notWestEndOfPasaz]).
        assertEquals(setOf("NTP-0-ULAZ", "NTP-0-ULAZ-FTN", "NTP-0-ULAZ-PASAZ-I"), exits)
        val nearest = exits.mapNotNull { graph.route("NTP-0-V1", it) }.minBy { it.durationSec }
        assertEquals("NTP-0-ULAZ-FTN", nearest.nodes.last().id)
        assertTrue(checkNotNull(resolveTarget(campus.building("NTP")!!.name!!, graph, campus)).isBuilding)
        assertFalse(checkNotNull(resolveTarget("204", graph, campus)).isBuilding)
        // Izmišljena sala NB-a (sve sale iz rasporeda su od 26.11.2026 ucrtane, osim Medicinskog fakulteta).
        val unmapped = checkNotNull(resolveTarget("999", graph, campus))
        assertTrue(unmapped.approximate)
        assertFalse(unmapped.isBuilding)
    }

    /**
     * Ulaz i prolaz zgrade su odvojeni od čvora iza sebe: izlazak kroz spoljna vrata uzima pravac kroz zid od tog čvora. MI (do 26.11.2026):
     * hodnik predvorja je išao do same tačke ulaza - ivica dužine 0, tačka nije izlazila napolje. Prag kao u PdrLocator.leaveThroughOuterDoor
     * (0,1 m); ITC glavni ulaz je 0,2 m od hodnika.
     */
    @Test
    fun entrancesAndPassages_haveLengthToInnerNode() {
        for (edge in graph.edges) {
            val a = graph.node(edge.fromId)!!
            val b = graph.node(edge.toId)!!
            if (a.buildingId != b.buildingId || a.buildingId == CAMPUS_ID) continue
            if (setOf(a.type, b.type).none { it == NodeType.ULAZ || it == NodeType.PROLAZ }) continue
            assertTrue("${a.id} - ${b.id}", distance(graph.position(a), graph.position(b)) >= 0.1)
        }
    }

    /** Hemija i Hemija 2 iz rasporeda su MI 11 u prizemlju MI-a (teren 26.11.2026; do tada privremeno NB, bez mesta na planu). */
    @Test
    fun chemistry_isMi11() {
        for (room in listOf("Hemija", "Hemija 2")) {
            val target = checkNotNull(resolveTarget(room, graph, campus))
            assertFalse(room, target.approximate)
            assertEquals(room, "MI 11", target.node.name)
            assertEquals(room, PlaceLocation.Room(MiPlan, 0), placeLocation(room, graph, campus))
        }
    }

    /** Početna i obaveštenje: ucrtana sala -> zgrada i sprat, inače samo naziv zgrade / mesta van kampusa. */
    @Test
    fun placeLocation_roomFloorOrBuildingName() {
        mapOf(
            "204" to PlaceLocation.Room(NbPlan, 2), "204A" to PlaceLocation.Room(NbPlan, 2),
            "O12" to PlaceLocation.Room(NbPlan, 0), "NTP-307" to PlaceLocation.Room(NtpPlan, 3),
            "Kula 905" to PlaceLocation.Room(KulaPlan, 9), "GRID-1" to PlaceLocation.Room(AmfPlan, -1),
            "MF-27" to PlaceLocation.Named("Medicinski fakultet"),
            "Nastavni blok" to PlaceLocation.Named(campus.building("NB")!!.name!!),
            "Menza" to PlaceLocation.Named("Menza"),
            "ITC04" to PlaceLocation.Room(ItcPlan, 0), "ITCA1" to PlaceLocation.Room(ItcPlan, 3),
            "MI 24-A" to PlaceLocation.Room(MiPlan, 0), "MI 125" to PlaceLocation.Room(MiPlan, 1),
            "MI B5" to PlaceLocation.Named(campus.building("MI")!!.name!!),
        ).forEach { (place, location) -> assertEquals(place, location, placeLocation(place, graph, campus)) }
        assertNull(placeLocation("Hodnik", graph, campus))
    }

    /**
     * "Ovde sam" izborom prostorije: tačka ide na vrata sale na njenom spratu; sala sa dvoja vrata (204) - vrata bliža dosadašnjoj
     * poziciji. Sale bez čvora vrata (vezane pravo za hodnik) - tačka hodnika; takvih je samo pet, u NTP-u.
     */
    @Test
    fun roomDoor_doorOfRoom_nearestOfTwo() {
        val withoutDoor = graph.rooms.filter { roomDoor(graph, it).type != NodeType.VRATA }.mapNotNull { it.name }.sorted()
        assertEquals(listOf("NTP-119", "NTP-122", "NTP-124", "NTP-223", "NTP-322"), withoutDoor)
        for (room in graph.rooms) {
            val door = roomDoor(graph, room)
            assertTrue(room.name, door.id != room.id && graph.neighbors(room.id).any { it.first.id == door.id })
            assertEquals(room.name, room.floor, door.floor)
            assertEquals(room.name, room.buildingId, door.buildingId)
        }
        val room = graph.room("204")!!
        val doors = graph.neighbors(room.id).map { it.first }.filter { it.type == NodeType.VRATA }
        assertEquals(2, doors.size)
        for (d in doors) assertEquals(d.id, roomDoor(graph, room, d.x to d.y).id)
    }

    /** Izbor prostorije pored sebe: prvo sale prikazanog sprata, pa ostale te zgrade, pa ostale; svaka sala jednom. */
    @Test
    fun roomsNearFirst_shownFloorThenBuildingThenRest() {
        val names = roomsNearFirst(graph.rooms, "NTP", 3)
        assertEquals(graph.rooms.size, names.size)
        assertEquals(names.size, names.toSet().size)
        val byName = graph.rooms.associateBy { it.name!! }
        val groups = names.map { byName.getValue(it).let { n -> if (n.buildingId == "NTP" && n.floor == 3) 0 else if (n.buildingId == "NTP") 1 else 2 } }
        assertEquals(groups.sorted(), groups)
        assertTrue(names.indexOf("NTP-331") < names.indexOf("NTP-117"))
        assertTrue(names.indexOf("NTP-117") < names.indexOf("204"))
        assertEquals(graph.rooms.mapNotNull { it.name }.sorted(), roomsNearFirst(graph.rooms, null, null))
    }

    /** Svaka sala iz rasporeda ima zgradu, osim onih za koje se zna da je ne znamo. */
    @Test
    fun allScheduleRooms_haveBuildingOrKnownUnknown() {
        val schedule = Json { ignoreUnknownKeys = true }
            .decodeFromString<ScheduleData>(File("src/main/assets/schedule.json").readText())
        // MF-: Medicinski fakultet, van kampusa (namerno nije na mapi). Sve ostale sale imaju zgradu.
        val unknown = listOf("MF-")
        schedule.timetables.flatMap { it.classes }.map { it.room }.distinct()
            .filter { room -> unknown.none { room.startsWith(it) } }
            .forEach { assertNotNull(it, resolveTarget(it, graph, campus)) }
    }
}
