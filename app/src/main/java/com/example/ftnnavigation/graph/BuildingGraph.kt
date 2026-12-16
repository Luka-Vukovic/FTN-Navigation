package com.example.ftnnavigation.graph

import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Vektorski proizvod (m²) do koga su tri čvora na istoj pravoj ([BuildingGraph.forLocating]: čvor usput na hodniku se preskače). */
private const val COLLINEAR_M2 = 0.01

/** Dimenzije plana sprata u metrima - pretvaraju relativne koordinate čvorova u metre. */
data class FloorScale(val widthM: Float, val heightM: Float)

/** Tačka u metrima zajedničkog koordinatnog sistema (kampusa); y raste naniže, kao na ekranu. */
data class PointM(val x: Double, val y: Double)

/**
 * Gde je plan u zajedničkom sistemu: tačka (0, 0) plana je u [originX]/[originY] (metri), a
 * plan je zarotiran za [rotationDeg] u smeru kazaljke na satu. Podrazumevano plan počinje u
 * koordinatnom početku bez rotacije - dovoljno za graf jedne zgrade.
 */
data class PlanPlacement(
    val scale: FloorScale,
    val originX: Double = 0.0,
    val originY: Double = 0.0,
    val rotationDeg: Double = 0.0,
) {
    private val cos = cos(Math.toRadians(rotationDeg))
    private val sin = sin(Math.toRadians(rotationDeg))

    /** Relativna tačka plana (0..1) u metre. */
    fun toMeters(x: Float, y: Float): PointM {
        val dx = x * scale.widthM.toDouble()
        val dy = y * scale.heightM.toDouble()
        return PointM(originX + dx * cos - dy * sin, originY + dx * sin + dy * cos)
    }

    /** Tačka u metrima u relativne koordinate plana (obrnuto od [toMeters]); van plana je van 0..1. */
    fun toRelative(p: PointM): Pair<Float, Float> {
        val ex = p.x - originX
        val ey = p.y - originY
        val dx = ex * cos + ey * sin
        val dy = -ex * sin + ey * cos
        return (dx / scale.widthM).toFloat() to (dy / scale.heightM).toFloat()
    }
}

/**
 * Težine za A*; sva vremena su u sekundama. [crowdFactor] (gužva između časova) množi
 * vreme hoda i stepenica - mora biti >= 1, inače heuristika precenjuje i A* nije optimalan.
 */
data class RoutingProfile(
    val walkingSpeedMps: Double = 1.3,
    val stairsUpSecPerFloor: Double = 18.0,
    val stairsDownSecPerFloor: Double = 12.0,
    val liftWaitSec: Double = 45.0,
    val liftSecPerFloor: Double = 4.0,
    /** Npr. kolica ili povreda - stepenice se ne koriste, ostaje lift. */
    val avoidStairs: Boolean = false,
    /** Lift se ne koristi (podešavanje "Bez lifta") - samo stepenice. */
    val avoidLift: Boolean = false,
    val crowdFactor: Double = 1.0,
    /**
     * Gužva po zgradi ([Node.buildingId] -> faktor >= 1; nema = 1): množi hod i stepenice u toj zgradi, na ivici između dve
     * zgrade veći od dva. Procena iz rasporeda ([com.example.ftnnavigation.campus.crowdFactors]).
     */
    val buildingCrowd: Map<String, Double> = emptyMap(),
    /**
     * Zgrade u kojima se lift ne koristi osim uz [avoidStairs]. NB: lift je "uglavnom samo kad neko baš ne može da ide
     * stepenicama" (korisnik, 08.10.2026), a teren 29.10.2026: "kod NB po defaultu treba preferirati stepenice".
     */
    val liftOnlyAvoidingStairs: Set<String> = setOf(NbPlan.BUILDING_ID),
    /**
     * Kazna (s) za svako sledeće stepenište ili lift na ruti - samo za izbor rute, ne ulazi u [Route.durationSec]. Teren
     * 29.10.2026, AMF -> NB 307: "ne treba da se neko penje na prvi sprat Kule, pa pređe u NB ... gledati da se stepenice
     * koriste u jednom cugu". Sa 30 s je ruta AMF −1 -> ITC III išla napolje (umesto prolazom: S2 u AMF-u, pa stepenište ITC-a).
     */
    val stairwellChangeSec: Double = 20.0,
    /**
     * Stepeništa i liftovi koje studenti retko koriste ([verticalOf] ključ, npr. "NTP/S3"). Teren 30.10.2026, korisnik: "treba
     * preferirati opcije koje studenti uobičajeno koriste u kretnji, poput S1, S2, L1, L2 u NTP-u, stepenice u NB ... a ovo
     * ostalo može da se bira kod najbržeg"; AMF S2 (široko stepenište) "se retko koristi, samo do INT i do toaleta" - ruta
     * A2 -> Skriptarnica je išla njime i ~45 m suterenom, a ide se preko S1.
     */
    val uncommonVerticals: Set<String> = UNCOMMON_VERTICALS,
    /**
     * Stepeništa retka samo u prolazu kroz zgradu: kazna kao za [uncommonVerticals] kad ni početak ni cilj rute nisu u toj
     * zgradi. Spirala Kule (teren 30.10.2026 popodne, NB I -> Skriptarnica: ruta prolazom u Kulu I pa spiralom u P; korisnik je
     * išao stepeništem NB-a u P pa kroz Kulu P, "ruta duža"). Do kancelarija Kule se i dalje ide spiralom, ne liftom.
     */
    val uncommonTransitVerticals: Set<String> = UNCOMMON_TRANSIT_VERTICALS,
    /** Kazna (s) za ulazak na stepenište/lift iz [uncommonVerticals] - kao [stairwellChangeSec], samo za izbor rute. */
    val uncommonVerticalSec: Double = 60.0,
    /** Stepeništa i liftovi ([BuildingGraph.firstVertical] ključ) kojima se sprat ne menja - za drugu ponudu rute ([preferNearerVertical]). */
    val excludedVerticals: Set<String> = emptySet(),
    /**
     * Zgrade čiji se spoljni ulaz (ULAZ kampusa - ulaz zgrade) koristi samo kad je početak ili cilj rute u toj zgradi: kazna
     * [uncommonEntranceSec] za prolazak kroz njega, samo za izbor rute. Teren 26.11.2026 (ispred NB-a -> Biblioteka, snimak ekrana): ruta
     * spolja do glavnog ulaza Kule, pa kroz Kulu i trem; korisnik: "inače je uobičajeno da se koriste ulazi NB i AMF, ovaj samo ako se
     * baš ide do prostorije u Kuli".
     */
    val uncommonEntranceBuildings: Set<String> = UNCOMMON_ENTRANCE_BUILDINGS,
    val uncommonEntranceSec: Double = 60.0,
) {
    init {
        require(walkingSpeedMps > 0) { "walkingSpeedMps mora biti > 0" }
        require(stairwellChangeSec >= 0) { "stairwellChangeSec mora biti >= 0" }
        require(uncommonVerticalSec >= 0) { "uncommonVerticalSec mora biti >= 0" }
        require(uncommonEntranceSec >= 0) { "uncommonEntranceSec mora biti >= 0" }
        require(crowdFactor >= 1.0) { "crowdFactor mora biti >= 1" }
        require(buildingCrowd.values.all { it >= 1.0 }) { "gužva po zgradi mora biti >= 1" }
        require(!(avoidStairs && avoidLift)) { "bez stepenica i bez lifta - nema promene sprata" }
    }

    /** Ukupna gužva na ivici [from] - [to]: [crowdFactor] i gužva zgrade (veća od dve, ako ivica spaja zgrade). */
    fun crowdBetween(from: Node, to: Node): Double =
        crowdFactor * maxOf(buildingCrowd[from.buildingId] ?: 1.0, buildingCrowd[to.buildingId] ?: 1.0)

    /** Isti profil bez izbegavanja stepenica/lifta. */
    fun withoutAvoidance(): RoutingProfile = copy(avoidStairs = false, avoidLift = false)

    companion object {
        /** Podrazumevano retko korišćena stepeništa i liftovi ([uncommonVerticals]). */
        val UNCOMMON_VERTICALS = setOf("NTP/S3", "NTP/L3", "AMF/S2")

        /** Podrazumevano retka stepeništa u prolazu kroz zgradu ([uncommonTransitVerticals]). */
        val UNCOMMON_TRANSIT_VERTICALS = setOf("KULA/S")

        /** Podrazumevano zgrade sa spoljnim ulazom samo za tu zgradu ([uncommonEntranceBuildings]). */
        val UNCOMMON_ENTRANCE_BUILDINGS = setOf(KulaPlan.BUILDING_ID)

        /** "Najbrže": svako stepenište i lift ravnopravno, i lift NB-a. Spoljni ulaz Kule i dalje samo za Kulu (navika, ne brzina). */
        val FASTEST = RoutingProfile(liftOnlyAvoidingStairs = emptySet(), uncommonVerticals = emptySet(), uncommonTransitVerticals = emptySet())
    }
}

/**
 * Ruta kroz [nodes]; [lengthM] je pređeni put po spratovima (bez vertikale stepenica/lifta). [fallback]: po profilu
 * puta nema (npr. bez stepenica do sprata bez lifta), pa je ruta bez izbegavanja ([routeOrFallback]).
 */
data class Route(val nodes: List<Node>, val durationSec: Double, val lengthM: Double, val fallback: Boolean = false) {
    /** Trajanje za prikaz: minuti zaokruženi naviše, najmanje 1. */
    val minutes: Int get() = ceil(durationSec / 60).toInt().coerceAtLeast(1)
}

/** Ruta preko bližeg stepeništa/lifta sme biti sporija najviše ovoliko ([preferNearerVertical]). */
const val NEARER_VERTICAL_SLACK_SEC = 10.0

/**
 * Između ruta [candidates] (isti start, cilj isti ili jedan od izlaza): najbrža, osim kad je ruta sa kraćim hodom do prvog
 * stepeništa/lifta ([BuildingGraph.firstVertical]) sporija najviše [slackSec] - tada ona. Teren 03.11.2026 popodne, korisnik (NTP
 * III, izlaz): "Zbunjuje me zašto je predložen put preko S2 umesto S1" - S1 ~8 m od njega, S2 ~20 m u suprotnu stranu, a ruta preko
 * S2 i glavnog ulaza samo 5 s brža od S1 i "ULAZ - FTN"; "daj prednost bližem stepeništu do 10 s". Ruta bez promene sprata se ne
 * menja (najbrža ostaje i kad ne menja sprat).
 */
fun preferNearerVertical(graph: BuildingGraph, candidates: List<Route>, slackSec: Double = NEARER_VERTICAL_SLACK_SEC): Route? {
    val best = candidates.minByOrNull { it.durationSec } ?: return null
    val first = candidates.associateWith { graph.firstVertical(it) }
    if (first[best] == null) return best
    return candidates.filter { it.durationSec <= best.durationSec + slackSec && first[it] != null }
        .minWith(compareBy<Route> { first.getValue(it)!!.second }.thenBy { it.durationSec })
}

/**
 * Ruta do jednog od čvorova [targetIds] ([find]: ruta do cilja bez stepeništa/liftova iz drugog argumenta) uz prednost bližem
 * stepeništu ([preferNearerVertical]): ponude su rute do svakog cilja i, uz svaku koja menja sprat, ruta bez njenog prvog
 * stepeništa/lifta. Ruta bez izbegavanja ([Route.fallback]) nije druga ponuda za rutu po podešavanju, ni ruta preko retko
 * korišćenog stepeništa/lifta [uncommon] (AMF S2, NTP S3/L3, spirala Kule) - vreme ponude je bez kazne kojom ih A* izbegava.
 */
fun routeWithNearerVertical(
    graph: BuildingGraph,
    targetIds: List<String>,
    uncommon: Set<String> = RoutingProfile.UNCOMMON_VERTICALS + RoutingProfile.UNCOMMON_TRANSIT_VERTICALS,
    find: (targetId: String, excluded: Set<String>) -> Route?,
): Route? {
    val routes = targetIds.mapNotNull { find(it, emptySet()) }
    val others = routes.mapNotNull { r ->
        graph.firstVertical(r)?.let { (vertical, _) ->
            find(r.nodes.last().id, setOf(vertical))?.takeIf { it.fallback == r.fallback && graph.verticals(it).none { v -> v in uncommon } }
        }
    }
    return preferNearerVertical(graph, routes + others)
}

/**
 * Ruta po [profile] ([find] je bilo koji poziv rute grafa); ako je nema, a profil izbegava stepenice ili lift, ruta bez
 * izbegavanja sa [Route.fallback] - AMF, F-blok i MI nemaju lift, a na V sprat NB-a se stiže samo stepenicama.
 */
inline fun routeOrFallback(profile: RoutingProfile, find: (RoutingProfile) -> Route?): Route? {
    find(profile)?.let { return it }
    if (!profile.avoidStairs && !profile.avoidLift) return null
    return find(profile.withoutAvoidance())?.copy(fallback = true)
}

/**
 * Graf učitan iz baze: zgrade i spoljni graf kampusa. Svaka zgrada ([Node.buildingId]) ima
 * svoj [PlanPlacement], pa su sve dužine u metrima istog sistema i ivica sme da spaja dve
 * zgrade (ulaz sa stazom, spojni prolaz). Svi spratovi zgrade dele smeštaj (u PoC-u svi
 * koriste isti placeholder plan); kad stignu pravi planovi, smeštaj ide po spratu.
 */
class BuildingGraph(
    val nodes: List<Node>,
    val edges: List<Edge>,
    private val placements: Map<String, PlanPlacement>,
) {
    /** Graf u kome sve zgrade dele plan [scale] bez pomeraja (npr. jedna zgrada). */
    constructor(nodes: List<Node>, edges: List<Edge>, scale: FloorScale) :
        this(nodes, edges, nodes.map { it.buildingId }.distinct().associateWith { PlanPlacement(scale) })

    private val byId = nodes.associateBy { it.id }
    private val positions = nodes.associate { it.id to placement(it.buildingId).toMeters(it.x, it.y) }
    private val adjacency: Map<String, List<Pair<Node, EdgeType>>>

    /** HOD ivice sa stepenicima ([Edge.steps]), u oba smera - "bez stepenica" ih ne koristi. */
    private val stepEdges: Set<Pair<String, String>> =
        edges.filter { it.steps }.flatMap { listOf(it.fromId to it.toId, it.toId to it.fromId) }.toSet()

    init {
        val adj = HashMap<String, MutableList<Pair<Node, EdgeType>>>()
        for (edge in edges) {
            val a = requireNotNull(byId[edge.fromId]) { "Ivica ka nepostojećem čvoru: ${edge.fromId}" }
            val b = requireNotNull(byId[edge.toId]) { "Ivica ka nepostojećem čvoru: ${edge.toId}" }
            val floors = abs(a.floor - b.floor)
            require(
                when (edge.type) {
                    // Spratovi različitih zgrada su samo nazivi (trem iz prizemlja Kule ulazi u AMF na -1).
                    EdgeType.HOD -> floors == 0 || a.buildingId != b.buildingId
                    EdgeType.STEPENICE -> floors == 1
                    EdgeType.LIFT -> floors >= 1
                },
            ) { "Ivica ${edge.type} ${a.id} - ${b.id} povezuje pogrešne spratove" }
            adj.getOrPut(a.id) { mutableListOf() } += b to edge.type
            adj.getOrPut(b.id) { mutableListOf() } += a to edge.type
        }
        adjacency = adj
    }

    /** Ivice po paru krajeva, u oba smera. */
    private val edgeIndex: Map<Pair<String, String>, Edge> =
        edges.flatMap { listOf((it.fromId to it.toId) to it, (it.toId to it.fromId) to it) }.toMap()

    /** Ivica između čvorova [aId] i [bId] (smer nije bitan), ili null ako nisu susedi. */
    fun edge(aId: String, bId: String): Edge? = edgeIndex[aId to bId]

    /**
     * Ivica samo za rutu, ne za lociranje (map-matching i prolazi je ne vide):
     * - krak stepeništa (sa stepenicima) pravo od dna kraka do prolaza u drugu zgradu - NB I sprat: niz desni krak na
     *   međupodest i u prolaz ka Amfiteatrima (30.10.2026). Pri silasku I -> P korisnik napravi par koraka pravo po podestu pre
     *   okreta ka drugom kraku, pa je lociranje to uzimalo za izlazak u prolaz (replay 19.10. i 30.10.2026);
     * - podest sprata između dna dva kraka (NB, ispred lifta, 30.10.2026): tačka u holu se lepila za njega, pa posle povratka
     *   sa kraka više nije ulazila na stepenište (replay 12.10.2026, NB II). Hod po stepeništu vodi putanja krakova.
     * - ivica označena u planu ([Edge.routeOnly]): AMF prizemlje, trake uz zidove pred S1 (teren 16.11.2026) - graf za lociranje je
     *   nema ([forLocating]).
     */
    fun routeOnly(edge: Edge): Boolean {
        if (edge.routeOnly) return true
        val a = node(edge.fromId) ?: return false
        val b = node(edge.toId) ?: return false
        if (a.type == NodeType.STEPENISTE && b.type == NodeType.STEPENISTE) return edge.type == EdgeType.HOD
        if (!edge.steps) return false
        val types = setOf(a.type, b.type)
        return NodeType.STEPENISTE in types && NodeType.PROLAZ in types
    }

    /**
     * Ivica samo za lociranje, ne za rutu: ravna veza hodnika sa prolazom do koga ruta ide krakom ([routeOnly]: stepenište -> prolaz
     * na istom spratu). F prizemlje: pasarela je na međupodestu (krakom naviše pa desno), ali lociranje je drži vezanu pravo za
     * hodnik (replay 04.10.2026 - korisnik je iz hodnika išao ravnim hodom ka njoj). Teren 09.11.2026 (F 010 -> Skriptarnica,
     * snimak ekrana): linija rute je išla hodnikom pored kraka i preko podesta ("opet čudna ponuđena putanja").
     * I ivica označena u planu ([Edge.locateOnly]): AMF prizemlje, sredina hodnika pred S1 - ruta ide trakama uz zidove (teren
     * 16.11.2026: "da ne sugeriše aplikacija da se ide ka sredini, pa opet u stranu").
     */
    fun locateOnly(edge: Edge): Boolean = (edge.fromId to edge.toId) in locateOnlyEdges

    /**
     * Graf za lociranje: bez ivica samo za rutu ([routeOnly]) do prolaza koji lociranje drži ravnom vezom sa hodnikom ([locateOnly]) -
     * F prizemlje: krak do pasarele. Za lociranje je taj prolaz isti kao do 09.11.2026 (sa krakom su se u replay-u menjali ulazak na
     * krak i izlazak na pasarelu). Isti čvorovi (ista id), bez tih ivica; ako ih nema - isti graf. Bez ivica označenih samo za rutu
     * ([Edge.routeOnly]: AMF prizemlje, trake uz zidove pred S1 - lociranje je isto kao do 16.11.2026). Čvor koji posle toga ostane
     * samo usput na pravoj liniji hodnika (kraj trake na glavnom hodniku) se preskače - hodnik je opet jedna ivica: lociranje uči pravac
     * hodnika samo na dugim ivicama, pa je deljenje ivice menjalo replay (teren 16.11.2026, prva verzija traka).
     */
    fun forLocating(): BuildingGraph {
        val gates = passageLocateOnlyEdges.map { it.first }.toSet()
        val drop = edges.filter { it.routeOnly || (routeOnly(it) && (it.fromId in gates || it.toId in gates)) }.toMutableSet()
        val add = mutableListOf<Edge>()
        for (id in edges.filter { it.routeOnly }.flatMap { listOf(it.fromId, it.toId) }.toSet()) {
            val kept = edges.filter { (it.fromId == id || it.toId == id) && it !in drop }
            if (kept.size != 2 || kept.any { it.type != EdgeType.HOD || it.steps || it.locateOnly }) continue
            val (a, b) = kept.map { requireNotNull(byId[if (it.fromId == id) it.toId else it.fromId]) }
            if (a.floor != b.floor || a.buildingId != b.buildingId) continue
            val p = position(byId.getValue(id))
            val pa = position(a)
            val pb = position(b)
            val cross = (pa.x - p.x) * (pb.y - p.y) - (pa.y - p.y) * (pb.x - p.x)
            if (abs(cross) > COLLINEAR_M2) continue
            drop += kept
            add += Edge(a.id, b.id, EdgeType.HOD)
        }
        return if (drop.isEmpty()) this else BuildingGraph(nodes, edges - drop + add, placements)
    }

    /** Ivice samo za lociranje: ravne veze hodnika sa prolazom ([passageLocateOnlyEdges]) i označene u planu ([Edge.locateOnly]). */
    private val locateOnlyEdges: Set<Pair<String, String>> by lazy {
        passageLocateOnlyEdges + edges.filter { it.locateOnly }.flatMap { listOf(it.fromId to it.toId, it.toId to it.fromId) }
    }

    private val passageLocateOnlyEdges: Set<Pair<String, String>> by lazy {
        val result = HashSet<Pair<String, String>>()
        for (gate in nodes.filter { it.type == NodeType.PROLAZ }) {
            val near = neighbors(gate.id).filter { (n, _) -> n.buildingId == gate.buildingId && n.floor == gate.floor }
            val byFlight = near.any { (n, _) -> n.type == NodeType.STEPENISTE && edge(gate.id, n.id)?.let(::routeOnly) == true }
            if (!byFlight) continue
            for ((n, type) in near) {
                val e = edge(gate.id, n.id) ?: continue
                if (type != EdgeType.HOD || e.steps || n.type == NodeType.STEPENISTE || routeOnly(e)) continue
                result += gate.id to n.id
                result += n.id to gate.id
            }
        }
        result
    }

    /** Prolaz (id) sa ravnom vezom samo za lociranje ([passageLocateOnlyEdges]) -> dno kraka kojim se do njega stvarno ide. */
    fun passagesByFlight(): Map<String, Node> = passageLocateOnlyEdges.map { it.first }.distinct().mapNotNull { byId[it] }
        .filter { it.type == NodeType.PROLAZ }
        .mapNotNull { gate ->
            neighbors(gate.id).map { it.first }
                .firstOrNull { it.type == NodeType.STEPENISTE && it.floor == gate.floor && edge(gate.id, it.id)?.let(::routeOnly) == true }
                ?.let { gate.id to it }
        }.toMap()

    /** Sale (prostorije sa nazivom); toaleti su prostorije bez naziva i nisu odredište po nazivu. */
    val rooms: List<Node> get() = nodes.filter { it.type == NodeType.PROSTORIJA && it.name != null }

    fun node(id: String): Node? = byId[id]

    fun placement(buildingId: String): PlanPlacement =
        requireNotNull(placements[buildingId]) { "Nema smeštaja plana za zgradu $buildingId" }

    /** Položaj čvora u metrima zajedničkog sistema. */
    fun position(node: Node): PointM = positions.getValue(node.id)

    /** Sala po nazivu iz rasporeda. */
    fun room(name: String): Node? = nodes.find { it.type == NodeType.PROSTORIJA && it.name == name }

    /** Najbrža ruta po [profile], ili null ako je nema (nepoznat čvor ili nedostižan). */
    fun route(fromId: String, toId: String, profile: RoutingProfile = RoutingProfile()): Route? {
        val start = byId[fromId] ?: return null
        val goal = byId[toId] ?: return null
        // Stanje pretrage: čvor i poslednje stepenište/lift na putu do njega ([verticalOf]) - zbog
        // [RoutingProfile.stairwellChangeSec] ista tačka sa različitim stepeništem iza sebe nije isto stanje.
        val startState = SearchState(fromId, null)
        val best = hashMapOf(startState to 0.0)
        val seconds = hashMapOf(startState to 0.0)
        val cameFrom = HashMap<SearchState, SearchState>()
        // (f, g, stanje). Heuristika je dopustiva ali ne i konzistentna (menja oblik pri promeni
        // sprata), pa stanje može ponovo da se otvori - zato nema zatvorenog skupa.
        val open = PriorityQueue<Triple<Double, Double, SearchState>>(compareBy { it.first })
        open += Triple(heuristic(start, goal, profile), 0.0, startState)
        val uncommon = profile.uncommonVerticals +
            profile.uncommonTransitVerticals.filter { it.substringBefore('/') != start.buildingId && it.substringBefore('/') != goal.buildingId }
        val uncommonEntrances = profile.uncommonEntranceBuildings - start.buildingId - goal.buildingId
        // Najbolje vreme do čvora preko bilo kog stepeništa. Stanje sporije od njega za više od kazne koju bi drugo stanje najviše platilo
        // na nastavku puta (promena stepeništa, i ulazak na ovo ako je retko) ne može dati bolju rutu, pa se ne širi. Bez toga se svaki čvor
        // širio za svako stepenište i lift posebno: 45-95 ms po ruti sa 8 zgrada, lista slobodnih prostorija 3-27 s (16.12.2026). Spojni
        // prolaz se ne odbacuje - nastavak puta sa njega zavisi i od zgrade iz koje se došlo.
        val bestAtNode = hashMapOf(fromId to 0.0)
        fun isDominated(node: Node, vertical: String?, g: Double): Boolean {
            if (node.type == NodeType.PROLAZ) return false
            val reached = bestAtNode[node.id] ?: return false
            val slack = profile.stairwellChangeSec + (if (vertical != null && vertical in uncommon) profile.uncommonVerticalSec else 0.0)
            return g > reached + slack
        }

        while (open.isNotEmpty()) {
            val (_, g, state) = open.poll()!!
            if (g > best.getValue(state)) continue // zastareo unos
            val id = state.nodeId
            if (id == toId) {
                val nodes = generateSequence(state) { cameFrom[it] }.map { byId.getValue(it.nodeId) }.toList().asReversed()
                val lengthM = nodes.zipWithNext { a, b -> if (a.floor == b.floor || a.buildingId != b.buildingId) distanceM(a, b) else 0.0 }.sum()
                return Route(nodes, seconds.getValue(state), lengthM)
            }
            val node = byId.getValue(id)
            // Sala nije usputni čvor (ni sala sa dva ulaza, npr. 205, ni amfiteatar sa zadnjim vratima).
            if (node.type == NodeType.PROSTORIJA && id != fromId) continue
            if (isDominated(node, state.vertical, g)) continue
            // Spojnim prolazom (čvor kampusa između dve zgrade) se ne vraća u zgradu iz koje je došao: trem Kule vodi na
            // oba nivoa AMF-a, a pasarela na oba nivoa F-a - to bi bila promena sprata bez stepenica, sa obilaskom do
            // težišta prolaza (sa kaznom za drugo stepenište ruta AMF −1 -> F 208 je tako išla kroz trem).
            val cameFromBuilding = cameFrom[state]?.let { byId.getValue(it.nodeId).buildingId }
                ?.takeIf { node.type == NodeType.PROLAZ && it != node.buildingId }
            for ((next, type) in neighbors(id)) {
                if (next.buildingId == cameFromBuilding) continue
                if (type != EdgeType.HOD && verticalOf(next) in profile.excludedVerticals) continue
                if (type == EdgeType.HOD && (id to next.id) in locateOnlyEdges) continue
                val step = cost(node, next, type, profile) ?: continue
                val vertical = if (type == EdgeType.HOD) state.vertical else verticalOf(next)
                val changed = vertical != state.vertical
                val penalty = (if (state.vertical != null && changed) profile.stairwellChangeSec else 0.0) +
                    (if (changed && vertical != null && vertical in uncommon) profile.uncommonVerticalSec else 0.0) +
                    (if (uncommonEntrances.isNotEmpty() && throughEntrance(node, next, uncommonEntrances)) profile.uncommonEntranceSec else 0.0)
                val nextState = SearchState(next.id, vertical)
                val nextG = g + step + penalty
                if (nextG < (best[nextState] ?: Double.POSITIVE_INFINITY) && !isDominated(next, vertical, nextG)) {
                    best[nextState] = nextG
                    if (nextG < (bestAtNode[next.id] ?: Double.POSITIVE_INFINITY)) bestAtNode[next.id] = nextG
                    seconds[nextState] = seconds.getValue(state) + step
                    cameFrom[nextState] = state
                    open += Triple(nextG + heuristic(next, goal, profile), nextG, nextState)
                }
            }
        }
        return null
    }

    private data class SearchState(val nodeId: String, val vertical: String?)

    /**
     * Ivica [a] - [b] je spoljni ulaz zgrade iz [buildings] ([RoutingProfile.uncommonEntranceBuildings]): spaja ulaz kampusa
     * (K-U-...) i ulaz zgrade - oba čvora su ULAZ, iz različitih zgrada. Spojni prolazi (PROLAZ) se ne računaju.
     */
    private fun throughEntrance(a: Node, b: Node, buildings: Set<String>): Boolean =
        a.buildingId != b.buildingId && a.type == NodeType.ULAZ && b.type == NodeType.ULAZ &&
            (a.buildingId in buildings || b.buildingId in buildings)

    /**
     * Prvo stepenište ili lift kojim [route] menja sprat (ključ kao [RoutingProfile.excludedVerticals], npr. "NTP/S2") i hod do
     * njega u metrima (sa delom do prvog čvora, kao [Route.lengthM]); null - ruta ne menja sprat.
     */
    fun firstVertical(route: Route): Pair<String, Double>? {
        val nodes = route.nodes
        val change = (0 until nodes.size - 1).firstOrNull { i ->
            edge(nodes[i].id, nodes[i + 1].id)?.type.let { it == EdgeType.STEPENICE || it == EdgeType.LIFT }
        } ?: return null
        val after = (change until nodes.size - 1).sumOf { i ->
            val a = nodes[i]
            val b = nodes[i + 1]
            if (a.floor == b.floor || a.buildingId != b.buildingId) distanceM(a, b) else 0.0
        }
        return verticalOf(nodes[change + 1]) to (route.lengthM - after).coerceAtLeast(0.0)
    }

    /** Stepeništa i liftovi kojima [route] menja sprat (ključevi kao [firstVertical]). */
    fun verticals(route: Route): Set<String> =
        route.nodes.zipWithNext().filter { (a, b) -> edge(a.id, b.id)?.type.let { it == EdgeType.STEPENICE || it == EdgeType.LIFT } }
            .map { (_, b) -> verticalOf(b) }.toSet()

    /**
     * Stepenište ili lift kome pripada čvor [node] (kraj STEPENICE/LIFT ivice): zgrada i ključ iz id-ja bez sprata i bez
     * sufiksa dna kraka naniže - NB-1-S-D i NB-2-S su isto stepenište "NB/S", NTP-0-L2 lift "NTP/L2".
     */
    private fun verticalOf(node: Node): String {
        val key = node.id.split('-').drop(2).joinToString("-").removeSuffix("-D")
        return "${node.buildingId}/$key"
    }

    /**
     * Čvor zgrade [buildingId] najbliži tački ([x]/[y] relativno na plan sprata), samo tipova
     * [types] ako su zadati, ili null ako sprat nema takvih čvorova.
     */
    fun nearestNode(buildingId: String, floor: Int, x: Float, y: Float, types: Set<NodeType>? = null): Node? {
        val point = placement(buildingId).toMeters(x, y)
        return nodes.filter { it.buildingId == buildingId && it.floor == floor && (types == null || it.type in types) }
            .minByOrNull { distanceM(position(it), point) }
    }

    /**
     * Ruta od proizvoljne tačke (npr. PDR pozicije): pravom linijom do najbližeg čvora, pa A*.
     * Prvi deo puta je uračunat u vreme i dužinu; [Route.nodes] počinje tim čvorom.
     *
     * Sa [startTypes] (staze kampusa) ruta kreće sa najbliže tačke na HOD ivici između takvih čvorova, ne sa najbližeg
     * čvora: čvorovi staza su samo na raskrsnicama, pa je ruta iz sredine ulice išla do čvora u stranu i nazad (teren
     * 08.10.2026, snimci ekrana - "trougao" pored NTP-a).
     */
    fun routeFrom(
        buildingId: String,
        floor: Int,
        x: Float,
        y: Float,
        toId: String,
        profile: RoutingProfile = RoutingProfile(),
        startTypes: Set<NodeType>? = null,
    ): Route? {
        val point = placement(buildingId).toMeters(x, y)
        if (startTypes != null) {
            nearestEdgePoint(buildingId, floor, point, startTypes)?.let { (onEdge, legM) ->
                return routeFrom(onEdge, toId, profile)?.withLeg(legM, profile)
            }
        }
        val start = nearestNode(buildingId, floor, x, y, startTypes) ?: return null
        val legM = distanceM(position(start), point)
        return route(start.id, toId, profile)?.withLeg(legM, profile)
    }

    /**
     * Najbliža tačka [point] (metri) na HOD ivici između čvorova tipova [types] zgrade [buildingId] na spratu [floor], i
     * rastojanje do nje; null ako takvih ivica nema.
     */
    fun nearestEdgePoint(buildingId: String, floor: Int, point: PointM, types: Set<NodeType>): Pair<EdgePoint, Double>? {
        var best: Pair<EdgePoint, Double>? = null
        for (edge in edges) {
            if (edge.type != EdgeType.HOD) continue
            val a = byId.getValue(edge.fromId)
            val b = byId.getValue(edge.toId)
            if (a.buildingId != buildingId || b.buildingId != buildingId || a.floor != floor || b.floor != floor) continue
            if (a.type !in types || b.type !in types) continue
            val pa = position(a)
            val pb = position(b)
            val dx = pb.x - pa.x
            val dy = pb.y - pa.y
            val length2 = dx * dx + dy * dy
            val t = if (length2 == 0.0) 0.0 else (((point.x - pa.x) * dx + (point.y - pa.y) * dy) / length2).coerceIn(0.0, 1.0)
            val d = distanceM(PointM(pa.x + t * dx, pa.y + t * dy), point)
            if (best == null || d < best.second) best = EdgePoint(a, b, t) to d
        }
        return best
    }

    /**
     * Ruta od tačke na ivici (PDR pozicija posle map-matching-a): kroz onaj kraj ivice koji daje
     * kraće ukupno vreme. Deo ivice do tog kraja je uračunat; [Route.nodes] počinje tim krajem. Sa ravne veze prolaza samo za lociranje
     * ([passageLocateOnlyEdges]) kroz bliži kraj - njom se ne ide. Teren 25.11.2026 (F prizemlje, tačka kod pasarele): linija rute je išla
     * preko podesta pravo u hodnik ("nemoguća putanja, treba da se ide preko stepenica").
     */
    fun routeFrom(point: EdgePoint, toId: String, profile: RoutingProfile = RoutingProfile()): Route? {
        val edgeM = distanceM(point.from, point.to)
        val ends = listOf(point.from to point.t * edgeM, point.to to (1 - point.t) * edgeM)
        val usable = if ((point.from.id to point.to.id) in passageLocateOnlyEdges) listOf(ends.minBy { it.second }) else ends
        return usable
            .mapNotNull { (end, legM) -> route(end.id, toId, profile)?.withLeg(legM, profile) }
            .minByOrNull { it.durationSec }
    }

    /** Ruta produžena hodom od [legM] metara pre prvog čvora. */
    private fun Route.withLeg(legM: Double, profile: RoutingProfile) = copy(
        durationSec = durationSec + legM / profile.walkingSpeedMps * profile.crowdBetween(nodes.first(), nodes.first()),
        lengthM = lengthM + legM,
    )

    internal fun neighbors(id: String): List<Pair<Node, EdgeType>> = adjacency[id].orEmpty()

    /** Vreme prolaska ivice u sekundama; null = profil je ne dozvoljava. */
    internal fun cost(from: Node, to: Node, type: EdgeType, profile: RoutingProfile): Double? = when (type) {
        // Krak do podesta / pasarela na podest: vreme kao hod (kratko), ali sa stepenicima.
        EdgeType.HOD -> if (profile.avoidStairs && (from.id to to.id) in stepEdges) null else {
            distanceM(from, to) / profile.walkingSpeedMps * profile.crowdBetween(from, to)
        }
        EdgeType.STEPENICE -> if (profile.avoidStairs) null else {
            val floors = to.floor - from.floor
            val perFloor = if (floors > 0) profile.stairsUpSecPerFloor else profile.stairsDownSecPerFloor
            abs(floors) * perFloor * profile.crowdBetween(from, to)
        }
        EdgeType.LIFT -> if (profile.avoidLift || (!profile.avoidStairs && from.buildingId in profile.liftOnlyAvoidingStairs)) null else {
            profile.liftWaitSec + abs(to.floor - from.floor) * profile.liftSecPerFloor
        }
    }

    /**
     * Donja granica preostalog vremena: na istom spratu vazdušna linija (i između zgrada -
     * sve je u metrima istog sistema), inače najjeftinija promena sprata (horizontalni deo se
     * preskače - planovi spratova ne moraju biti poravnati). Različite zgrade na različitim spratovima: 0
     * (nivoi zgrada nisu iste visine - prolaz sme da poveže prizemlje jedne sa -1 druge).
     */
    private fun heuristic(node: Node, goal: Node, profile: RoutingProfile): Double {
        if (node.floor == goal.floor) return distanceM(node, goal) / profile.walkingSpeedMps
        if (node.buildingId != goal.buildingId) return 0.0
        val perFloor = minOf(profile.stairsUpSecPerFloor, profile.stairsDownSecPerFloor, profile.liftSecPerFloor)
        return abs(node.floor - goal.floor) * perFloor
    }

    private fun distanceM(a: Node, b: Node): Double = distanceM(position(a), position(b))

    private fun distanceM(a: PointM, b: PointM): Double = hypot(a.x - b.x, a.y - b.y)
}
