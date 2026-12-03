package com.example.ftnnavigation.poc

import androidx.compose.ui.geometry.Offset
import com.example.ftnnavigation.campus.BuildingDetector
import com.example.ftnnavigation.campus.CAMPUS_ID
import com.example.ftnnavigation.campus.CampusBuilding
import com.example.ftnnavigation.campus.CampusData
import com.example.ftnnavigation.campus.GpsFix
import com.example.ftnnavigation.campus.contains
import com.example.ftnnavigation.campus.distanceToWallM
import com.example.ftnnavigation.campus.maxDepthM
import com.example.ftnnavigation.graph.BuildingGraph
import com.example.ftnnavigation.graph.EdgePoint
import com.example.ftnnavigation.graph.EdgeType
import com.example.ftnnavigation.graph.INDOOR_BUILDINGS
import com.example.ftnnavigation.graph.IndoorBuilding
import com.example.ftnnavigation.graph.MapMatcher
import com.example.ftnnavigation.graph.MatchedPosition
import com.example.ftnnavigation.graph.NbPlan
import com.example.ftnnavigation.graph.Node
import com.example.ftnnavigation.graph.NodeType
import com.example.ftnnavigation.graph.OpenArea
import com.example.ftnnavigation.graph.PlanPoint
import com.example.ftnnavigation.graph.PointM
import com.example.ftnnavigation.graph.Route
import com.example.ftnnavigation.graph.SpiralPath
import com.example.ftnnavigation.graph.StairPath
import com.example.ftnnavigation.graph.indoorBuilding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** Gde je PDR pozicija: sprat zgrade sa planom, ili kampus ([CAMPUS_ID], sprat 0). */
data class PdrPlace(val buildingId: String, val floor: Int = 0) {
    val isCampus: Boolean get() = buildingId == CAMPUS_ID

    /** Zgrada sa planom; null na kampusu. */
    val building: IndoorBuilding? get() = indoorBuilding(buildingId)

    companion object {
        val CAMPUS = PdrPlace(CAMPUS_ID)
    }
}

/** Zašto je pozicija preskočila (za praćenje Mape i snimak). */
enum class PlaceReason {
    /** Korisnik je označio gde je (start ili rekalibracija). */
    RUCNO,

    /**
     * Korisnik je izabrao prostoriju pored sebe ("Ovde sam" bez dodira na mapi): pozicija na vratima sale ([PdrLocator.setPosition]
     * bez merenja smera - ne zna se koliko je daleko od vrata stajao).
     */
    SALA,

    /** Sa kampusa kroz ulaz u zgradu sa planom. */
    ULAZ,

    /** Ulazak je bio prerani: posle njega hoda uz zid, ne u zgradu - nazad na kampus ([ENTRY_CHECK_MIN_M]). */
    NIJE_USAO,

    /** Iz zgrade kroz vrata ili spojni prolaz (u drugu zgradu ili na kampus). */
    PROLAZ,

    /** GPS je potvrdio da je korisnik napolju, a PDR je još bio u zgradi. */
    GPS_IZLAZ,

    /** GPS se uporno ne slaže sa PDR-om napolju - pozicija prebačena na GPS. */
    GPS_SKOK,

    /** Stepenicama na drugi sprat (okret na podestu između dva leta, [StairWalk]). */
    STEPENICE,

    /** Liftom: prepoznata vožnja ([LiftRide]) ili izbor sprata u pitanju ([LiftPrompt]). */
    LIFT,

    /**
     * Samo u snimku: pozicija u trenutku Start-a (teren 05.10.2026 - "Ovde sam" pre Start-a se ne snima, pa replay nije
     * znao odakle je snimak krenuo).
     */
    START,
}

// Napolju: koraci + GPS (jednodimenzionalni Kalman po poziciji). Vrednosti su procena, NISU proverene na terenu.

/** Nesigurnost koju doda jedan korak (m²): smer i dužina koraka nisu tačni. */
private const val STEP_VARIANCE_M2 = 0.5

/** GPS lošiji od ovoga se napolju ne koristi. */
private const val MAX_FUSE_ACCURACY_M = 30f

/** GPS dalji od pozicije od ovoliko sigma je sumnjiv (skok), ne povlači tačku. */
private const val GATE_SIGMAS = 3.0

/** Posle ovoliko uzastopnih sumnjivih GPS lokacija veruje se GPS-u (PDR je odlutao). */
private const val MAX_GPS_OUTLIERS = 5

/** Nesigurnost pozicije na ulazu / posle ručnog označavanja (m²). */
private const val KNOWN_VARIANCE_M2 = 4.0

/**
 * Posle "Ovde sam" napolju GPS se ne koristi ([PdrLocator.markedOutdoors]) dok se ne složi sa tačkom (do svoje tačnosti, a bar
 * [MARK_AGREE_M]) ili dok korisnik ne pređe [MARK_TRUST_M]. Teren 23.11.2026, ispred NB-a: korisnik stoji 19 m ispred glavnog ulaza,
 * GPS (prijavljena tačnost 3,6-8 m) ga drži 20 m južnije; tri puta "Ovde sam" i sva tri puta je posle 4-7 s GPS skok vratio tačku, pa
 * je ruta kretala iz zgrade (unutar obrisa, južno od ulaza). GPS se složio sa pravim mestom tek posle ~17 m hoda. Isto 10.11. (dvaput
 * za 30 s, kod AMF-a), 21.10. i 08.11.
 */
private const val MARK_AGREE_M = 6.0
private const val MARK_TRUST_M = 30.0

/**
 * Isto bez praćenja (koraka nema, pa se ne zna koliko je pređeno): GPS se ne koristi dok se sam ne pomeri ovoliko (a bar za svoju
 * tačnost) od prve lokacije posle "Ovde sam". Teren 24.11.2026, ispred NB-a: zaboravljen Start, "Ovde sam" stojeći - već prva GPS
 * lokacija je odnela tačku 9 m ("Odmah je pobegla tačka"). Procena.
 */
private const val MARK_GPS_MOVED_M = 10.0

/**
 * Smer zamrznut napolju ([PdrLocator.headingFrozen]): korak ide pravcem kojim se GPS pomerio u poslednjih ovoliko
 * sekundi ... Teren 19.10.2026, NB -> NTP u džepu sa ugašenim ekranom (415 s): koraci zamrznutim smerom su odvlačili tačku
 * do 20-23 m od GPS-a (tačnost 6-9 m), tri GPS skoka; tačka je posle toga u NTP ušla ~10 koraka kasno.
 */
private const val GPS_COURSE_NS = 10_000_000_000L

/** ... ako se pomerio bar ovoliko (inače korak ne pomera tačku - samo GPS). */
private const val GPS_COURSE_MIN_M = 3.0

/** Lokacije lošije od ovoga ne ulaze u pravac kretanja iz GPS-a. */
private const val GPS_COURSE_MAX_ACCURACY_M = 15f

/**
 * Pravac iz GPS-a u zgradi dok je smer zamrznut ([PdrLocator] indoorFrozenStep): samo do ovoliko metara od ulaska spolja ...
 * Teren 16.10.2026, NB: ekran ugašen ~3 min usred zgrade, korisnik stepenicama P -> III - pravac GPS-a (u NB-u loš) je tačku
 * odvukao, stepenice nisu prepoznate.
 */
private const val INDOOR_GPS_ENTRY_M = 40.0

/** ... i samo lokacije tačnosti do ovoliko (28.10.2026, hol NTP-a uz staklenu fasadu: 5-9 m). */
private const val INDOOR_GPS_MAX_ACCURACY_M = 10f

/**
 * Dužina koraka u zgradi najviše ovoliko ([PdrLocator.baseStepM]). Teren 28.10.2026 popodne: napolju naučeno 0,87-0,89 m (brz hod,
 * kadenca 0,53 s), a u zgradi je hod sporiji (0,57 s) - hodnik III NTP-a 32 m za 45 koraka (0,71 m), put u zgradama 108-147 %.
 * Replay svih snimaka: 0,82 najbolje (0,80 i niže kvare prelaze - tačka kasni do stepeništa i ugla hodnika; vidi CLAUDE.md).
 */
private const val INDOOR_MAX_STEP_M = 0.82f

/**
 * Isto, po zgradi (dugi hodnici). Deonice između dva "Ovde sam" u zgradama (46 pravih, 9-40 m): stvarni korak 0,72-0,76 m, bez veze sa
 * kadencom i vrhom ubrzanja; NB prizemlje je uz 0,82 tačno (put 99 %), AMF i F 109 %, NTP I 116 %. Teren 24.11.2026 (hodnik AMF-a 40 m:
 * put 119 %, tačka 8,6 m ispred - "Dosta problema sa nepreciznošću koraka danas"), isto 23.11. U NB-u i Kuli niža granica kvari prelaze (Kula: tačka kasni do ugla ka prolazu i skrene pogrešno) - tamo ostaje. U AMF-u
 * sa 0,75 tačka kasni do pasarele (do 12 s) - 0,79 (replay svih snimaka; vidi CLAUDE.md).
 */
private val INDOOR_MAX_STEP_BY_BUILDING = mapOf("AMF" to 0.79f, "F" to 0.75f, "NTP" to 0.75f)

/** Korak bez poznatog smera je nesigurniji ([STEP_VARIANCE_M2]): GPS jače povlači tačku. */
private const val FROZEN_STEP_VARIANCE_M2 = 1.5

/** Najviše ovoliko lokacija u pravcu kretanja (i kad lokacije nemaju vreme - testovi). */
private const val GPS_TRACK_MAX = 12

/**
 * Napolju, smer koraka naspram pravca GPS-a ([PdrLocator.courseError]): na pravoj deonici (GPS se pomerio bar
 * [COURSE_CHECK_MIN_M] za bar 3/4 [GPS_COURSE_NS], skoro pravo; bar [COURSE_MIN_STEPS] koraka istog pravca) razlika veća od
 * [COURSE_FIX_DEG] koja traje [COURSE_HOLD_NS] je pogrešno odstupanje telefona (džep), ne greška kompasa (ta je +-15°, uči se
 * iz "Ovde sam"); ispravka je srednja vrednost razlike na početku i kraju. Teren 21.10.2026 popodne, NB -> NTP u džepu: smer
 * koraka 40-130° pored pravca GPS-a ~2,5 min ("pogrešan smer,
 * skoro pa suprotan"), i u NTP ušao sa istim odstupanjem. Na snimcima 03.-21.10. (bez zamrznutog smera) razlika > 40° na 10 s
 * prozoru samo u džepu (17.10., 21.10.) i 4 puta pojedinačno. PROCENA.
 */
private const val COURSE_CHECK_MIN_M = 10.0
private const val COURSE_GPS_STRAIGHT = 0.9
private const val COURSE_MAX_ACCURACY_M = 10f
private const val COURSE_MIN_STEPS = 8
private const val COURSE_STEP_CONSISTENCY = 0.95
private const val COURSE_FIX_DEG = 40.0
private const val COURSE_AGREE_DEG = 20.0
private const val COURSE_HOLD_NS = 10_000_000_000L

/**
 * Ispravka smera napolju ([PdrLocator.learnOutdoorBias]): greška smera bez ispravke (smer koraka naspram pravca GPS-a na pravoj
 * deonici, kao [PdrLocator.courseError], do [OUTDOOR_MAX_ERROR_DEG]), medijana poslednjih [OUTDOOR_BIAS_SAMPLES] deonica, važi
 * od [OUTDOOR_MIN_SAMPLES]. Teren 22.10.2026: ispred NTP-a pokazivač ~20° ulevo - zajednička ispravka (−17°) je iz "Ovde sam"
 * u zgradama, a napolju kompas greši manje. Svi snimci 03.-22.10. (smer koraka bez ispravke naspram GPS-a, deonice od 10 s):
 * napolju srednje +6,5° (505 deonica), u zgradama +11,2° (93 "Ovde sam"); od 16.10. napolju ~0..+5°, u zgradama +9..+19°.
 * Zaboravlja se posle [OUTDOOR_FORGET_NS] bez nove deonice (dan, držanje telefona). PROCENA.
 */
private const val OUTDOOR_BIAS_SAMPLES = 9
private const val OUTDOOR_MIN_SAMPLES = 5
private const val OUTDOOR_MAX_ERROR_DEG = 30.0
private const val OUTDOOR_FORGET_NS = 20 * 60 * 1_000_000_000L

// Prelazi.

/** Ulazak: tačka bar ovoliko unutar obrisa zgrade sa planom ... */
private const val ENTER_DEPTH_M = 1.5

/**
 * ... i ulaz te zgrade najviše ovoliko daleko (inače je to GPS greška uz zid, ne ulazak). Bilo 12 m: na terenu
 * (03.10.2026, NTP) GPS i PDR su korisnika koji ide spolja uz zid držali ~4 m u obrisu, pa je ulazak okinuo
 * ~12 m (10 s) pre vrata; sa 6 m na istom snimku ~5 m pre vrata (GPS je tu promašivao ~6 m). Manje od 5 m na
 * tom snimku više ne okida - tada ostaje "Ovde sam".
 */
private const val ENTER_RADIUS_M = 6.0

/**
 * Kad su uslovi za ulazak ispunjeni, tačka je i dalje do [ENTER_RADIUS_M] od ulaza (teren 08.10.2026: NB 5,3 m - korisnik
 * "možda 7 koraka pre"; NTP opet prerano). Ulazak tek kad koraci pređu taj put ka ulazu (deo koraka u pravcu ulaza),
 * osim ovoliko (vrata, korak). Samo za ulazak u obrisu: ulazak po pravcu koraka ([ENTER_STEPS_NEAR_M]) čeka ceo put do vrata
 * (teren 17.10.2026, AMF: "skoro 10 koraka prerano"; bez popusta i u obrisu je NB 09.10. kasnio 5 m više).
 */
private const val ENTER_SLACK_M = 1.0

/** Ulazak koji čeka se otkazuje ako se tačka udalji od ulaza više od ovoga. */
private const val ENTER_CANCEL_M = 12.0

/**
 * Provera ulaska: posle ovoliko hoda od ulaza (pomeraj koraka, ne zbir) tačka na grafu mora da se odmakne od ulaza bar
 * [ENTRY_PROGRESS_RATIO] tog pomeraja - inače korisnik ne ide u zgradu nego uz zid, pa se vraća napolje (ako i pomeraj
 * ide više od [ENTRY_ALONG_WALL_DEG] od pravca ulaz -> hodnik). Teren 09.10.2026 uveče, NTP: korisnik je išao pravo ka
 * PASAŽ-u i ~2 koraka od zida skrenuo uz zid ka glavnom ulazu - ulazak kroz PASAŽ, tačka je stajala na ulazu dok je on
 * hodao ~20 m uz zid, pa je kasnije "izašla" na drugom kraju PASAŽ-a. Mesto po koracima je tada bilo 4,3 m u obrisu
 * (greška smera i hod 1,5 m od zida), pa dubina u obrisu nije merilo.
 */
private const val ENTRY_CHECK_MIN_M = 4.0

private const val ENTRY_ALONG_WALL_DEG = 60.0

/**
 * Napolju, a tačka ovoliko duboko u obrisu zgrade sa planom [DEEP_STEPS] koraka zaredom -> u zgradi je, iako ulaz nije
 * prepoznat: na najbliži hodnik sprata ulaza. Teren 09.10.2026 uveče, NTP: posle vraćenog ulaska tačka je ~10 m od
 * glavnog ulaza (greška smera uz zid), pa je kroz hol išla "napolju" do 22 m u obrisu. GPS je istog dana korisnika koji
 * ide spolja uz zid držao do 11,6 m u obrisu - zato tek 15 m.
 *
 * Toliko duboko se može samo u NTP-u (najveća dubina obrisa 29,8 m; MI 12,5, AMF 13,9, NB 10,6, ITC 7,4 m). Posle vraćenog ulaska
 * ([PlaceReason.NIJE_USAO]) u istu zgradu prag je zato [DEEP_INSIDE_FRACTION] najveće dubine obrisa, bar [DEEP_INSIDE_MIN_M] (NTP 15,
 * AMF 8,3, MI 7,5, NB 6,4, ostale 6 m) - korisnik je bio na njenim vratima. Teren 30.11.2026, MI (glavni ulaz, LG 002 -> MI D5):
 * ulazak je okinuo na vratima, a prvih ~9 koraka u predvorju išlo je ~70° pored (i GPS je bio 8-10 m istočno) - provera "hod uz
 * zid" ga je vratila napolje, pa je tačka 65 s išla "napolju" kroz zgradu, 6-10 m u obrisu MI, do "Ovde sam" ("mapa nije prešla
 * u unutrašnjost MI"). Uvek (bez vraćenog ulaska) niži prag ne sme: 10.11.2026 je GPS korisnika ispred NB-a držao 5-7 m u obrisu, a
 * tačku do 10 m - lažan ulazak 40 s pre vrata (replay).
 */
private const val DEEP_INSIDE_M = 15.0

private const val DEEP_INSIDE_FRACTION = 0.6

private const val DEEP_INSIDE_MIN_M = 6.0

/** Niži prag "duboko u obrisu" posle vraćenog ulaska važi dok je tačka do ovoliko od tog ulaza. */
private const val REJECTED_DEEP_RADIUS_M = 30.0

private const val DEEP_STEPS = 3

/**
 * Ulazak duboko u obrisu: korisnik je ušao kroz ulaz kome je trag koraka napolju prošao najbliže (do [DEEP_ENTRY_NEAR_M]),
 * a hod posle tog mesta ide ka unutra (do [DEEP_ENTRY_INWARD_DEG] od pravca ulaz -> hodnik) - tačka na taj ulaz, pa ti
 * koraci kroz zgradu. Teren 10.10.2026, NTP: GPS i PDR su korisnika držali ~9 m zapadno od glavnog ulaza, pa je tačka
 * "duboko u obrisu" stavljena 16 m od vrata (na granu sale 001) - "sa zakašnjenjem, par koraka ispred mene".
 */
private const val DEEP_TRAIL_STEPS = 40

private const val DEEP_ENTRY_NEAR_M = 12.0

private const val DEEP_ENTRY_INWARD_DEG = 45.0

/** Posle ovoliko hoda od ulaza (zbir koraka) provera prestaje - korisnik je u zgradi. */
private const val ENTRY_CHECK_MAX_M = 12.0

private const val ENTRY_PROGRESS_RATIO = 0.5

/**
 * Ulazak i bez tačke u obrisu: tačka najviše ovoliko od ulaza, a poslednjih [ENTER_STEPS] koraka ide kroz vrata ka unutra
 * (do [ENTER_STEP_ANGLE_DEG] od pravca ulaz -> hodnik). Teren 09.10.2026, NB: koraci su išli na zapad kroz glavni ulaz, a
 * GPS (5-8 m) je tačku vukao na sever uz zid - ostala je napolju ~35 s, do "Ovde sam".
 */
private const val ENTER_STEPS_NEAR_M = 4.0

/** Ulazak po GPS-u kroz vrata ([PdrLocator] gpsThroughDoor): tačnost, dubina iza vrata, bočno odstupanje, tačka do vrata. */
private const val GPS_DOOR_ACCURACY_M = 5.5f
private const val GPS_DOOR_DEPTH_M = 4.0
private const val GPS_DOOR_LATERAL_M = 2.5
private const val GPS_DOOR_POINT_M = 10.0

/**
 * ... i u poslednjih [GPS_DOOR_WINDOW_NS] lokacija na liniji vrata (do [GPS_DOOR_AT_M] iza njih, do [GPS_DOOR_AT_LATERAL_M] u stranu).
 * Bočno je bilo 3 m: teren 02.12.2026, ITC glavni ulaz (NB 107 -> ITCS-01) - GPS (tačnost 3-4 m) je skretanje sa staze uz fasadu u
 * vrata zagladio, liniju vrata prešao 6-8 m u stranu, pa 4-11 m iza vrata išao tačno njihovim pravcem (do 1 m u stranu); tačka je
 * ušla kroz zid, Mapa nije prešla na ITC, korisnik je "Ovde sam" dodirnuo u predvorju.
 */
private const val GPS_DOOR_WINDOW_NS = 10_000_000_000L
private const val GPS_DOOR_AT_M = 2.0
private const val GPS_DOOR_AT_LATERAL_M = 8.0

/**
 * Ulazi bez ulaska po GPS-u kroz vrata: PASAŽ NTP-a je javni natkriveni prolaz kroz zgradu (GPS u njemu radi kao napolju, kroz
 * njega i pored njega se prolazi) - replay 29.10.2026: GPS i koraci kroz istočni kraj PASAŽA, a korisnik je ušao 28 s kasnije
 * na glavnom ulazu FTN-a (promašaj 4,7 -> 32 m). I ranije lažni ulasci kroz PASAŽ (19.10. i 27.10.).
 */
private val GPS_DOOR_EXCLUDED = setOf("NTP-0-ULAZ-PASAZ-I", "NTP-0-ULAZ-PASAZ-Z")

/**
 * Ulazi posle kojih se greška smera iz "Ovde sam" ne uči (meri se i javlja, [HeadingCheck.Measured.reliable] false): kompas u
 * predvorju MI greši 60-70° na promenljivu stranu (30.11.2026 udesno, 01.12.2026 ujutru ulevo). Teren 01.12.2026, posle pomeranja
 * ulaza MI na kampusu na vrata sa plana: ulazak je jutros ostao, pa je "Ovde sam" u predvorju izmerio −13,7° (popodne +17,6°), a
 * naučena ispravka je smer u hodniku (271°, tačan) okrenula 13° - tačka je promašila stepenište A|B (824,9 s: drugo mesto).
 */
private val NO_BIAS_ENTRANCES = setOf("MI-0-ULAZ")

private const val ENTER_STEPS = 3

/** Ulazak po tragu samo po koracima ([PdrLocator.stepsThroughDoor]): poslednjih ovoliko koraka (~12 m)... */
private const val SHADOW_STEPS = 15

/**
 * ... a tačka (GPS je vuče) najviše ovoliko od vrata. Replay svih snimaka sa 15 m: pravi ulasci (NB 09.10. i 29.10.) 7-8 m, lažni
 * (pogrešan smer koraka - džep, odmah posle izlaska; GPS ih posle 7-9 s vrati napolje) 9,8-14,2 m (21.10. Kula, 28.10. NB i ITC).
 */
private const val SHADOW_POINT_NEAR_M = 9.0

private const val ENTER_STEP_ANGLE_DEG = 50.0

/**
 * Isto, za ulaz kroz koji je tačka upravo izašla: strože. Teren 17.10.2026, NTP: posle izlaska na glavni ulaz FTN-a korisnik
 * je išao uz zid ka garaži (311-318°), a pravac ulaz -> hodnik u grafu je ~272° (hodnik iza vrata je malo u stranu) - 40-46°,
 * pa je tačka posle 5 s opet "ušla". Uz zid je i inače blizu 45°, pravo kroz vrata do ~20°.
 */
private const val EXITED_ENTER_STEP_ANGLE_DEG = 30.0

/** Tačka na grafu je na kraju hodnika (na čvoru prolaza/ulaza). */
private const val AT_GATE_M = 0.3

/** Izlazak kroz kraj hodnika: slobodna PDR pozicija je bar ovoliko iza čvora, napolje. */
private const val PASS_BEYOND_M = 1.0

/** Prolaz se završava skretanjem ovoliko pred krajem ([PdrLocator] passageStep) - PROCENA. */
private const val PASS_END_TURN_M = 1.5
private const val PASS_END_TURN_MIN_DEG = 60.0
private const val PASS_END_TURN_MAX_DEG = 135.0

/** Izlazak kroz spoljna vrata kad tačka kasni ([PdrLocator] leaveThroughOuterDoor): slobodna pozicija iza linije zida bar ovoliko... */
private const val OUTER_DOOR_BEYOND_M = 0.3

/** ... ona i tačka na grafu najviše ovoliko od vrata... */
private const val OUTER_DOOR_NEAR_M = 5.0

/** ... i bar jedan od poslednjih [OUTER_DOOR_STEPS] koraka do ovoliko od pravca kroz zid. */
private const val OUTER_DOOR_HEADING_DEG = 30f
private const val OUTER_DOOR_STEPS = 3

/** Posle prelaza bar ovoliko koraka bez novog prelaza (da tačka ne skače napred-nazad na vratima). */
private const val MIN_STEPS_BETWEEN_CHANGES = 4

/**
 * Izlazak po GPS-u tek kad je GPS bar ovoliko od zida zgrade (napolju). Teren 05.10.2026, NTP: korisnik unutra, a GPS
 * ~20 s 8-10 m ispred zgrade (tačnost 3-8 m), pa skok u zgradu (13-21 m).
 */
private const val GPS_EXIT_WALL_M = 15.0

/** Izlazak po GPS-u samo uz lokaciju tačnosti do ovoliko (vidi [PdrLocator.onGps]). */
private const val GPS_EXIT_MAX_ACCURACY_M = 10f

/** Izlazak po GPS-u: ako je PDR bio ovoliko blizu ulaza, izašao je na tom ulazu. */
private const val GPS_EXIT_GATE_M = 8.0

/**
 * Izlazak po GPS-u tek posle ovoliko hoda od ulaska u zgradu ili od "Ovde sam" u njoj. Teren 21.10.2026, AMF −1: GPS je
 * posle ulaska odlutao ~15 m ka zapadu (tačnost 7-10 m) dok je korisnik išao hodnikom - izlazak 5 s posle ulaska, dvaput,
 * i 7 s posle "Ovde sam" u hodniku (drugi put posle 16 m hoda). Pravi GPS izlasci na snimcima: 12.10. NTP, 16.10. AMF.
 */
private const val GPS_EXIT_MIN_WALK_M = 30.0

// Stepenice (vrednosti su procena; snimci sa terena: letovi od 12-14 koraka, podest stepeništa NTP ~5 x 4 m).

/** Ulazak u stepenište: tačka na grafu na ivici do čvora stepeništa, najviše ovoliko od njega (ili pola ivice). */
private const val STAIR_ENTER_M = 1.5

/**
 * Ulazak u stepenište iz hodnika samo korakom do ovoliko od pravca hodnik -> stepenište (na planu, sa ispravkom smera).
 * Bilo 90°: korak skoro popreko je puštao tačku na krak dok je korisnik išao pored stepeništa ili od njega (analiza
 * promašaja 12.10.2026: NTP II 08.10. 25 m, NTP P 10.10. 11 m - korak 70-87° od pravca; NB P 09.10. 9 m - 71°).
 */
private const val STAIR_ENTER_DEG = 50f

/** Ulazak na krak koji je u grafu HOD ivica: bar jedan od ovoliko poslednjih koraka pune dužine ([PdrLocator.onlyWeakSteps]). */
private const val FLIGHT_ENTER_STEPS = 4

/** ... i ne stariji od ovoga (posle stajanja se raniji hod ne računa). */
private const val FLIGHT_ENTER_NS = 4_000_000_000L

/**
 * Ulazak u stepenište iz hodnika samo u hodu: bar jedan od poslednja dva razmaka koraka je korak hoda (od [STAIR_ENTER_MIN_GAP_NS]
 * do [STAIR_ENTER_MAX_GAP_NS]). Teren 03.11.2026 (NTP II, stajao pored S2 i osvrtao se): "koraci" premeštanja u mestu (razmaci
 * 1,7 / 0,30 / 0,34 / 1,6 / 1,4 s, okret 64°) - kapija ih je pustila kao slab hod u ruci, a tačka na kratkoj kosoj ivici do dna
 * kraka je ušla na krak (korisnik: "ipak jeste dok stojim"). Na svim snimcima pravilo pogađa 13 od 394 ulaska (većinom dupli
 * koraci 0,3 + 0,3 s - ulazak kasni korak). Probano i strože: "tri razmaka bez stajanja" odlaže ~100 ulazaka posle stajanja, a
 * "dva razmaka, zajedno bar 0,8 s" odbija prve korake posle starta (17.10.2026, NTP III: 0,33 + 0,40 s) - replay svih snimaka
 * gori (3,53 -> 3,55 m; lančane promene silazaka 17.10. i 29.10.).
 */
private const val STAIR_ENTER_MAX_GAP_NS = 1_300_000_000L
private const val STAIR_ENTER_MIN_GAP_NS = 380_000_000L

/**
 * Let - okret - let dok tačka nije na stepeništu računa se kao stepenište ako je prvi let počeo najviše ovoliko od
 * čvora stepeništa (tačka odluta: PDR korak je 0,8 m, a gazište ~0,3 m). Okret u hodniku tik uz stepenište sa letovima
 * od bar 6 koraka bi se ovde pogrešno video kao sprat - nije proveravano na terenu.
 */
private const val STAIR_NEAR_M = 5.0

/**
 * Pun krug na spiralnom stepeništu ([SPIRAL_STAIRS]) počinje najviše ovoliko od čvora stepeništa (stepenište Kule je 4,9 x 3,3 m).
 * Bilo 4 m: posle grafa Kule I pod pravim uglovima (27.10.2026: od prolaza iz NB-a uz zid do prstena, ne koso preko stepeništa)
 * tačka je ~5 m od čvora kad okret počne, pa silazak odmah posle prolaza (18.10.) nije prepoznat.
 */
private const val SPIRAL_NEAR_M = 5.0

/** Na spiralu ([PdrLocator.startSpiral]) se ulazi do ovoliko od čvora stepeništa ... */
private const val SPIRAL_ENTER_M = 2.0

/** ... korakom do ovoliko od pravca prvog kraka. */
private const val SPIRAL_ENTER_DEG = 50f

/** Okret suprotno od smera spirale za ovoliko (od najdaljeg) - nije na spirali. */
private const val SPIRAL_BACK_DEG = 70f

/** Posle promene sprata: okret nazad za ovoliko - silazak niz spiralu (19.10. šetanje smera u mestu: 97°; 20.10. silazak: 157°). */
private const val SPIRAL_DESCENT_BACK_DEG = 135f

/** ... a okret opet napred za ovoliko od najmanjeg - nov krug (šetanje smera u mestu). */
private const val SPIRAL_RESUME_DEG = 45f

/**
 * Posle poslednjeg gazišta kraka još ovoliko koraka pravo pre nego što se smatra da je sišao (korisnik: "svako poslednje gazište
 * je veće, kvadratno, kao neki prelaz, pa se tu može napraviti i dva koraka"). Bilo 2: teren 20.10.2026, Kula I -> II - prvi
 * krak 5 koraka (dva kratka pre gazišta, pa skretanje kroz dva koraka na podestu), tačka je posle 5. koraka sišla sa spirale.
 */
private const val SPIRAL_OVERRUN_STEPS = 4

/** ... osim na prvom kraku posle promene sprata (tamo se izlazi u hodnik istim pravcem - ostaje 2 kao ranije). */
private const val SPIRAL_OVERRUN_AFTER_FLOOR_STEPS = 2

/**
 * Posle sprata iz punog kruga ([PdrLocator] spiralNearby) okret se broji dalje; ako se hod po stepeništu završi (okret nazad,
 * pravo, predugo) posle bar ovoliko okreta u istom smeru, to je još jedan sprat - poslednji krug nema okret ka sledećem kraku.
 * Teren 20.10.2026, Kula II -> P: drugi krug je do izlaska u prizemlje imao ~255°, pa je P promašen (ostalo I).
 */
private const val SPIRAL_CARRY_DEG = 225f

/**
 * ... a na poslednjem kraku kruga, kad je sprat već promenjen, ovoliko: skretanje u sledeći krug je postepeno (teren 19.10.2026
 * uveče, Kula P -> II: posle promene na I sprat 9-10 koraka na kraku ka zapadu dok smer ne pređe pola okreta ka severu) -
 * sa 2 je tačka sišla sa spirale na I spratu i II sprat nije prepoznat.
 */
private const val SPIRAL_LANDING_OVERRUN_STEPS = 4

/** Pun krug spirale menja sprat samo ako ima bar [SPIRAL_LOOP_STAIR_STEPS] koraka sa znakom stepenica ([StairGait]) od ovoliko. */
private const val SPIRAL_LOOP_STAIR_SCORE = 0.5f

/**
 * ... Ne medijana kruga: krug se završava i hodom posle stepeništa (18.10.2026 P -> I: 9 koraka sa znakom >= 0,5, pa 9 koraka
 * hodnikom - medijana 0,2), a penjanje ima slabiji znak od silaska. Šetanje po II 28.10.: jedan takav korak.
 */
private const val SPIRAL_LOOP_STAIR_STEPS = 3

/**
 * Prvi krak spirale: koraci sa znakom stepenica ispod ovoga pre prvog koraka sa znakom su prilaz (podest ispred prvog gazišta),
 * ne gazišta ...
 */
private const val SPIRAL_APPROACH_SCORE = 0.3f

/** ... najviše ovoliko - posle toga to je hod hodnikom pored stepeništa ([PdrLocator] replayAsCorridor). */
private const val SPIRAL_APPROACH_STEPS = 6

/** Posle okreta nazad na spratu ovoliko koraka sme nazad na spiralu u drugom smeru ([PdrLocator] returnToSpiral). */
private const val SPIRAL_RETURN_STEPS = 4

/**
 * Stajanje bar ovoliko (bez koraka) posle silaska sa spirale na spratu dozvoljava ponovni ulazak, nazad ([PdrLocator]
 * reenterAfterPause). Teren 09.11.2026, Kula II: 23 s.
 */
private const val SPIRAL_REENTER_PAUSE_NS = 5_000_000_000L

/** ... u prvih ovoliko koraka posle stajanja. */
private const val SPIRAL_PAUSE_REENTER_STEPS = 4

/** Krug naviše okrenut unazad je silazak ([PdrLocator] looksLikeDescent) samo uz bar ovoliko koraka sa znakom stepenica ... */
private const val SPIRAL_DESCENT_KNOWN_STEPS = 4

/** ... a ponavlja se od prvog koraka bliže pravcu prvog kraka naniže od ovoliko ([PdrLocator] replayAsDescent). */
private const val SPIRAL_DESCENT_START_DEG = 45f

/**
 * Let pored stepeništa sa nacrtanim krakovima mora ići pravcem krakova (do ovoliko, sa ispravkom smera). Greška smera u
 * zgradama je do ~15-20° (teren 03.-10.10.2026); lažna promena 10.10. (NB I sprat) je imala let ~90° od kraka.
 */
private const val FLIGHT_AXIS_DEG = 50f

/** Isto, kad je tačka na stepeništu ([PdrLocator.changeFloorOnStairs]) - tada je stepenište verovatnije, prag širi. */
private const val ON_STAIR_FLIGHT_AXIS_DEG = 65f

/**
 * Let posle okreta pored stepeništa (tačka nije na njemu) bar ovoliko koraka (na stepeništu [FLIGHT_STEPS]). Teren
 * 10.10.2026, NB I sprat: hod po holu tik uz stepenište tamo-amo pravcem krakova - "let" od 11 koraka, okret ulevo,
 * "let" od 8 koraka; pravi krak NB/NTP ima 12-14 koraka.
 */
private const val NEAR_SECOND_FLIGHT_STEPS = 9

/**
 * Tačka na stepeništu ili do ovoliko od čvora stepeništa sa više nivoa -> [PdrLocator.nearStairs] (smer hoda iz ubrzanja
 * se ne koristi). Krak sa podestom je ~4-6 m od čvora (NTP, NB).
 */
private const val STAIR_DIRECTION_NEAR_M = 8.0

/** Koliko poslednjih koraka van stepeništa se pamti za prepoznavanje leta. */
private const val WATCH_STEPS = 60

/** Korak na stepenicama se po planu pomera samo za dubinu gazišta (korisnik: "više koraka uz manju pređenu distancu"). */
private const val STAIR_STEP_M = 0.3f

/** Na stepeništu tačka ostaje najviše ovoliko od čvora stepeništa. */
private const val STAIR_RADIUS_M = 3.0

/** Izlazak sa stepeništa bez krakova u prolaz ([PdrLocator.stairGateAhead]): prolaz do ovoliko od stepeništa... */
private const val STAIR_GATE_M = 10.0

/** ... u pravcu ravnog hoda do ovoliko (i bliže pravcu nego hodnik)... */
private const val STAIR_GATE_DEG = 75f

/** ... posle bar ovoliko koraka istog smera. */
private const val STAIR_GATE_RUN_STEPS = 5

/**
 * Izlazak sa stepeništa: hod (kratkim koracima) od čvora stepeništa ka hodniku bar ovoliko, pravcem koji nije let
 * ([StairWalk.leaves]). Bilo 2 m bez provere pravca: na F (03.10.2026) treći let ide ka hodniku i tačka je izlazila usred
 * silaska.
 */
private const val STAIR_EXIT_M = 1.2

/** Ispravka sprata ("Ovde sam") do ovoliko koraka posle promene na stepeništu uči smer okreta tog stepeništa. */
private const val STAIR_LEARN_STEPS = 80

// Stepenište sa krakovima ([StairPath], teren 05.10.2026): tačka ide krakom, preko međupodesta, pa drugim krakom - kao
// na crtežu korisnika (NB: levo od lifta gore, iza lifta, desno od lifta). Ranije je stajala do 3 m od čvora stepeništa
// ("vrtela se u krugu"), a posle promene sprata bila na čvoru kraka naviše - "vezao me je za pogrešne stepenice".

/** Koraka po kraku za prikaz (snimci 05.10.2026: krakovi NB i NTP S1 9-16 koraka). */
private const val FLIGHT_TREADS = 12

/**
 * Koraka po kraku po zgradi, kad se razlikuje od [FLIGHT_TREADS]. NTP: silazak III -> P 09.10.2026 - 14, 14, 12, 14, 15
 * koraka po kraku (korisnik: "aplikacija pretpostavlja manje stepenika nego što ih stvarno ima").
 */
private val FLIGHT_TREADS_BY_BUILDING = mapOf("NTP" to 14)

/**
 * Gazišta po stepeništu i kraku (sprat, donji krak - od sprata naviše do međupodesta), izbrojano u virtuelnoj turi FTN-a
 * (korisnik, 15.10.2026): NB - levi krakovi P, I, II i III po 11 (desni verovatno isto; na jednom prelazu ima i bočnih
 * stepenika na podestu - nije modelovano); AMF S1 - bočni krakovi 12, srednji (podest -> suteren) 13; NTP S1 - prvi krak iz
 * prizemlja 13, svi ostali 14. Snimci se slažu: NB 10-11 koraka po kraku, NTP silazak 15 (11-17). Teren 16.10.2026: NB "svuda
 * do trećeg sprata po 11" (potvrđeno), NTP S2 (bliže glavnom ulazu FTN-a) 12 po kraku, brojano 4 kraka od II do P.
 */
private val FLIGHT_TREADS_BY_STAIR: Map<String, (floor: Int, lower: Boolean) -> Int> = mapOf(
    "NB/S" to { _, _ -> 11 },
    "AMF/S1" to { _, lower -> if (lower) 13 else 12 },
    "NTP/S1" to { floor, lower -> if (floor == 0 && lower) 13 else 14 },
    "NTP/S2" to { _, _ -> 12 },
    // F-blok: krak naviše iz prizemlja ~13-14 gazišta (fotografija iz hola, teren 10.10.2026); ostali nisu brojani.
    "F/S" to { _, _ -> 13 },
    // DGG (korisnik, 12.11.2026): bočni krakovi ~11 gazišta, srednji iza lifta ~6 (deo međupodesta). Prvo (sa planova) 9 / 11.
    "DGG/S" to { _, _ -> 11 },
)

/**
 * Prvi krak od ulaska u stepenište najviše ovoliko koraka (sa prilazom: tačka stigne do dna kraka pre korisnika - NB I -> P
 * i NTP P -> I 05.10.2026: 18 koraka do okreta; sa 18 je tačka izlazila sa stepeništa tik pred okret). Kao
 * [StairWalk]: hod hodnikom je 25-77 koraka.
 */
private const val MAX_FIRST_FLIGHT_STEPS = 24

/** Korak dalje od ovoliko od pravca kraka je početak okreta (na podestu se okreće kroz 3-6 koraka). */
private const val TURN_START_DEG = 45f

/** Okret od ovoliko je završen (sledi let); do 180° tačka ide preko podesta srazmerno okretu. */
private const val TURN_DONE_DEG = 135f

/** Okret sa međupodesta koji se nastavi na prvim koracima drugog kraka (do ovolikog dela kraka) i dalje je okret. */
private const val LANDING_TURN_TAIL_PROGRESS = 0.4
private const val LANDING_TURN_MAX_DEG = 220f

/**
 * Korak pravo: promena smera od prethodnog koraka do ovoliko. Na krakovima se smer koraka menja do ~6-11°, a pri
 * okretu na podestu 10-20° po koraku (snimci 05.10.2026) - zato podest traži i više takvih koraka zaredom.
 */
private const val STRAIGHT_STEP_DEG = 10f

/** Okret na podestu je završen kad je smer ovoliko koraka zaredom stalan. */
private const val TURN_SETTLED_STEPS = 2

/** Posle silaska sa stepeništa ponovo ulazi tek posle ovoliko koraka (tačka je još kod dna kraka). */
private const val STAIR_REENTER_STEPS = 3

/** Pravo stepenište (bez okreta): sprat se menja posle ovolikog dela puta. */
private const val STRAIGHT_CHANGE_AT = 0.75

/**
 * Stepeništa sa izmerenim krakom od 12-14 gazišta (snimci 05.-12.10.2026): okret na prvom kraku pre [FULL_FLIGHT_TURN_AT]
 * kraka nije međupodest - korisnik se vratio niz krak (ili je hodao po holu uz stepenište pravcem kraka, pa nazad: NB I
 * sprat 10.10.2026 - posle zabrane grane lifta 12.10. tačka u tom holu stiže do kraka). AMF S1 (kraći srednji krak), F,
 * Kula i MI nisu mereni.
 */
private val FULL_FLIGHT_STAIRS = setOf("NB/S", "NTP/S1", "NTP/S2", "NTP/S3")

/** Vidi [FULL_FLIGHT_STAIRS]: deo kraka (po broju koraka) pre koga okret nije međupodest. */
private const val FULL_FLIGHT_TURN_AT = 0.6

/** Prvi korak na stepeništu dalje od ovoliko od smera kraka (na planu) - nije krenuo uz krak. */
private const val NOT_ON_FLIGHT_DEG = 100f

/**
 * Na prvom kraku (pre promene sprata) ovoliko koraka zaredom dalje od [OFF_FLIGHT_DEG] od smera kraka (na planu) -> nije
 * na kraku, nego hodnikom pored stepeništa: tačka se vraća u hodnik i ti koraci se ponove tamo. Teren 12.10.2026: NTP III
 * pored S1 hodnikom naniže (koraci 73-100° od kraka) - tačka je išla krakom i posle okreta u hodniku "sišla" na II; NTP II
 * posle silaska skrenuo ka liftovima (83-107°) - tačka je nastavila niz sledeći krak; AMF prizemlje pored S2 (koraci
 * suprotno od kraka) - tačka je sišla na -1 i ostala na stepeništu 30 m od korisnika.
 */
private const val OFF_FLIGHT_STEPS = 2

/** Vidi [OFF_FLIGHT_STEPS]. Na pravim krakovima su koraci do ~40° od kraka (kompas, ulazak sa strane). */
private const val OFF_FLIGHT_DEG = 60f

/**
 * Posle takvog povratka u hodnik ([OFF_FLIGHT_STEPS]) tačka ne ulazi na isto stepenište dok se ne udalji ovoliko od
 * njegovih čvorova na spratu (ponovljeni koraci bi je opet uveli).
 */
private const val OFF_FLIGHT_CLEAR_M = 3.0

/** Silazak vraćen u hodnik se nastavlja po znaku ubrzanja samo ovoliko koraka posle povratka ([descendAfterBounce]). */
private const val BOUNCE_DESCENT_STEPS = 8

// Znak "stepenice / ravan hod" iz ubrzanja ([StairGait]) - samo za silazak sa telefonom u ruci (analiza 15.10.2026: na
// kraku medijana 3 koraka ~0,8-1,8, na podestu i u hodniku do ~0,3; penjanje se slabije vidi, džep se ne vidi).

/** Znak se gleda preko ovoliko poslednjih koraka (medijana). */
private const val GAIT_STEPS = 3

/** Silazak počinje kad bar ovoliko od poslednjih [GAIT_STEPS] koraka ima znak od bar [DESCENT_START_SCORE]. */
private const val GAIT_START_STEPS = 2
private const val DESCENT_START_SCORE = 0.4f

/** Najviše ovoliko koraka na podestu pre prvog kraka - posle toga krak počinje i bez znaka (kao ranije). */
private const val DESCENT_HOLD_STEPS = 10

/** Stepeništa na koja se iz prolaza stiže pa silazi, a put prolaza je u grafu kraći od stvarnog ([PdrLocator] holdsPassageDescent). */
private val PASSAGE_HOLD_STAIRS = setOf("AMF/S1")

/** Poslednji krak silaska: medijana znaka ispod ovoga = ravan hod... */
private const val DESCENT_FLAT_SCORE = 0.1f

/** ... a tek posle ovolikog dela kraka (ranije je verovatnije usporavanje usred kraka). */
private const val DESCENT_FLAT_MIN_PROGRESS = 0.5

/** Posle očekivanog broja gazišta medijana znaka od bar ovoliko = još je na kraku... */
private const val DESCENT_STAIR_SCORE = 0.4f

/** ... najviše ovoliko koraka preko broja gazišta. */
private const val DESCENT_EXTRA_TREADS = 4

/** Penjanje, kraj prvog kraka ispred prolaza ([PdrLocator] stillOnFlight): medijana znaka od bar ovoliko = još se penje, najviše ovoliko koraka. */
private const val CLIMB_STAIR_SCORE = 0.4f
private const val CLIMB_EXTRA_TREADS = 8

/**
 * Silazak po znaku ([GAIT_START_STEPS] od [GAIT_STEPS] koraka bar [DESCENT_START_SCORE]): ulazak sa dna kraka naniže i
 * korakom do ovoliko od pravca kraka (inače [STAIR_ENTER_DEG]), a na prvom kraku koraci dalje od [OFF_FLIGHT_DEG] ne vraćaju
 * tačku u hodnik. Teren 02.11.2026, NB III -> P: kompas u stepeništu (lift je u sredini) 50-60° pored krakova na sva tri
 * kraka (isti dan II -> I ~10°; 03.10.2026 ~55°) - ulazak nije prepoznat ni na jednom spratu, četiri puta "Ovde sam".
 */
private const val STAIR_ENTER_GAIT_DEG = 75f

/**
 * "Ovde sam" na kraku stepeništa ([PdrLocator] tapFlight): dodir najviše ovoliko od ose kraka (najbliži krak), od
 * [TAP_FLIGHT_MIN_T] do [TAP_FLIGHT_MAX_T] dužine kraka od sprata. Prvi korak do [TAP_FLIGHT_DEG] od pravca kraka od sprata ->
 * hod po stepeništu od tog mesta (deo kraka do dodira kao pređeni koraci, [TAP_STEP_NS] razmaka). Korisnik (02.11.2026):
 * "da dugme Ovde sam radi i na stepenicama" - na terenu (NB III -> P) je dodir na kraku tačku stavljao na vrata 307.
 */
private const val TAP_FLIGHT_M = 1.5
private const val TAP_FLIGHT_MIN_T = 0.1

/** ... i najviše ovoliko - kraj kraka je podest (na planu se poklapaju podest naviše i naniže; NB P: podest ka Amfiteatrima). */
private const val TAP_FLIGHT_MAX_T = 0.9
private const val TAP_FLIGHT_DEG = 90f
private const val TAP_STEP_NS = 550_000_000L

/**
 * Posle dodira na kraku prvih ovoliko koraka potvrđuje hod krakom: silazak sa znakom ubrzanja - bar [GAIT_START_STEPS]
 * koraka sa znakom od [DESCENT_START_SCORE]; bez znaka (penjanje, džep) - svi do [TAP_CHECK_DEG] od pravca kraka. Inače
 * nazad na sprat (koraci se ponove kao hod). Replay 17.10.2026 (NTP III): "Ovde sam" na vrhu S1 je pao na crtež kraka, pa je
 * korisnik hodao po spratu (47°, 45°, 0°, 279° - krak 90°) - bez provere tačka je "sišla" na II.
 * Pri silasku važi i pravac (svi koraci uz krak), ne samo znak: teren 02.11.2026 popodne (F II, dva dodira na kraku naniže): prvi
 * koraci posle stajanja imaju slab znak (−1,2..0,2), a išli su pravo niz krak (69-86°, krak ~80°) - oba puta "nazad na sprat",
 * korisnik je na kraju ručno označio I sprat.
 */
private const val TAP_CHECK_STEPS = 4
private const val TAP_CHECK_DEG = 60f

/**
 * ... osim dodira blizu kraja kraka (bar ovoliko dužine kraka - međupodest): tu se koraci okreću na stranu drugog kraka, pa se
 * hod nastavlja ako se okret ne vraća na drugu stranu (više od [TAP_CHECK_DEG]) i stigne do pravca drugog kraka (do
 * [TAP_CHECK_DEG]) najkasnije posle [TAP_LANDING_CHECK_STEPS] koraka. Teren 01.12.2026 (ITC III -> II): "Ovde sam" na međupodestu
 * (krak 0,92), koraci 188, 212, 260, 288, 312, 334° (krak naniže 180°, okret udesno, drugi krak 0°) - "nije na kraku, nazad na
 * sprat", pa je korisnik sišao na II, a tačka hodala po III do sledećeg "Ovde sam".
 */
private const val TAP_LANDING_T = 0.75
private const val TAP_LANDING_CHECK_STEPS = 7

/** Dodir na međupodestu, a prvi korak je već okrenut ([PdrLocator] landingTurnAfterTap): toliko dodatih koraka okreta. */
private const val TAP_LANDING_TURN_STEPS = 2

/** Posle kraja drugog kraka još ovoliko koraka pravo -> korisnik je sišao sa stepeništa (podest sprata, hodnik). */
private const val EXIT_OVERFLOW_STEPS = 3

/**
 * Prolaz pravo ispred kraja kraka naniže do koga vodi samo ivica za rutu (NB I sprat: desnim krakom na međupodest i u stakleni
 * prolaz ka Amfiteatrima): toliko koraka pravo posle kraja kraka. Pri silasku I -> P korisnik napravi 3-4 koraka pravo do zida
 * podesta (1,9 m) pa se okreće ka drugom kraku - sa [EXIT_OVERFLOW_STEPS] je to bio lažan izlazak u prolaz (replay 19.10. i
 * 30.10.2026). Teren 31.10.2026 (106 -> A2): 9 koraka pravo u prolaz, tačka je stajala na podestu pa se vratila na I sprat.
 */
private const val FLIGHT_PASSAGE_STEPS = 6

/**
 * Iz prolaza na međupodest ([PdrLocator] arriveOnFlight): najviše ovoliko koraka do kraka i okreta ka njemu pre nego što krak počne.
 * Teren 08.11.2026 (pasarela -> F I): 3 koraka pravo do podesta, pa okret ulevo kroz 4 koraka (319, 307, 288, 270°, krak ~260°).
 */
private const val APPROACH_STEPS = 8

/** Uzastopni koraci nazad ka prolazu kojim je stigao ([PdrLocator] turnedBack). */
private const val BACK_GATE_STEPS = 2

/** Prolaz sa strane međupodesta pri silasku ([PdrLocator] sideGateDown): hod posle okreta do ovoliko od pravca ka njemu. */
private const val SIDE_GATE_DEG = 45f

/**
 * Posle prolaza na međupodest bez odredišta ([PdrLocator] PassageDescent): medijana znaka stepenica 3 koraka od ovoliko = silazak (na kraku
 * naniže ~0,8-1,8; teren 08.11.2026 i hodnik −1 ima pojedinačne korake do ~1,1, ali medijana uglavnom ~0,5)...
 */
private const val PASSAGE_DESCENT_SCORE = 0.75f

/**
 * ... u prvih ovoliko koraka posle dolaska. Bilo 8: teren 09.11.2026 (k-trem-up, replay sa ponovo puštenim detektorom) - sa podesta S1
 * preko podesta (3-4 koraka) pa bočnim krakom NAVIŠE, a znak penjanja je od 6. koraka bio 0,6-1,2 (medijana 0,82 na 8. koraku) - tačka
 * je lažno sišla na −1. Srednji krak naniže počinje odmah ispred trema (08.11.: silazak prepoznat posle 5 koraka), a do bočnih krakova
 * se ide preko podesta.
 */
private const val PASSAGE_DESCENT_STEPS = 6

/** Penjanje: prolaz sprata pored međupodesta ([PdrLocator] landingGateBeside) najviše ovoliko od kraja prvog kraka (F P: 1,3 m). */
private const val LANDING_BESIDE_GATE_M = 3.0

/** Vidi [PdrLocator] turningToSideGate: prolaz sa strane (ne pravo ispred kraka), smer još na putu ka njemu, koraci čekanja. */
private const val SIDE_GATE_MIN_DEG = 45f
private const val SIDE_GATE_WAIT_DEG = 90f
private const val SIDE_GATE_WAIT_STEPS = 4

/** Na podestu sprata ovoliko koraka pravo bez punog okreta -> nastavio je hodnikom, ne sledećim krakom. */
private const val LANDING_EXIT_STEPS = 4

/**
 * Isto, po stepeništu: DGG (build_dgg.py) ima tri kraka oko lifta u obliku slova U - srednji krak iza lifta (~6 gazišta) je u modelu deo
 * međupodesta, između dva okreta od po 90° (evakuacioni planovi, teren 12.11.2026).
 */
private val LANDING_EXIT_STEPS_BY_STAIR = mapOf("DGG/S" to 10)

/**
 * Vidi [PdrLocator] turnedToGate: uzastopni koraci ka prolazu (pored kraja kraka; preko međupodesta - sa 2 je tačka 23.11.2026 bila već u
 * AMF-u kad je korisnik na vratima prolaza označio "Ovde sam"); nazad na pravac kraka je do ovoliko od njega. Procena.
 */
private const val GATE_TURN_STEPS = 2
private const val ACROSS_GATE_STEPS = 4
private const val GATE_BACK_DEG = 30f

/** Krak naviše uporedo sa hodnikom ([PdrLocator] flightAlongsideCorridor): koliko je tačka najviše od dna, i znak 3 koraka. Procena. */
private val ALONGSIDE_FLIGHTS = setOf("F/S" to 0)
private const val ALONGSIDE_FLIGHT_M = 10.0
private const val ALONGSIDE_MIN_SCORE = 0.4f
private const val ALONGSIDE_MEDIAN_SCORE = 0.7f

/** Krak naviše po znaku kad kompas promašuje ([PdrLocator] flightByGait): koliko je tačka najviše od dna, i znak 3 koraka. Procena. */
private val GAIT_FLIGHTS = setOf("NTP/S2" to 0)
private const val GAIT_FLIGHT_M = 8.0
private const val GAIT_FLIGHT_MIN_SCORE = 0.6f
private const val GAIT_FLIGHT_MEDIAN_SCORE = 0.8f

/** Na vratima prolaza sa međupodesta okret nazad ([PdrLocator] turnAtGate) se prati najviše ovoliko koraka. */
private const val LANDING_GATE_STEPS = 8

/** Na vratima prolaza sa međupodesta korak do ovoliko od pravca vrata ide napred u prolaz ([PdrLocator] gateStep). */
private const val GATE_AHEAD_DEG = 70f

/**
 * Širok međupodest (NB: iza lifta): okret od dva puta po ~90° sa hodom popreko između. Kad je okret na međupodestu već bar
 * [LANDING_ACROSS_TURN_DEG], a sa međupodesta nema prolaza, do [LANDING_ACROSS_STEPS] koraka pravo je hod preko podesta, ne
 * izlazak. Teren 12.10.2026, NB II -> III: krak, okret na ~100°, 5 koraka popreko, okret na ~180°, krak - posle 4 koraka
 * pravo tačka je vraćena na dno kraka i promena sprata je izostala.
 */
private const val LANDING_ACROSS_TURN_DEG = 60f

/** Bočni krak naniže u grafu ([PdrLocator] sideDownFlight): najviše ovoliko ivica od dna kraka do ivice sa stepenicima. */
private const val MAX_DOWN_CHAIN_EDGES = 3

/** Od čvora stepeništa do vrata prolaza sa međupodesta najviše ovoliko čvorova (AMF S1 iz prizemlja: račvanje, traka, vrh kraka, podest). */
private const val LANDING_GATE_HOPS = 6

/** Bočni krak naniže: tačka na lancu pre vrha kraka ulazi na krak tek ovoliko blizu vrha (traka uz zid do kraka - AMF S1). */
private const val SIDE_FLIGHT_TOP_M = 1.0
private const val LANDING_ACROSS_STEPS = 8

/**
 * Drugi krak bez promene sprata posle ovoliko koraka: okret nije bio podest (korisnik se okrenuo i vratio istim krakom,
 * ili let nije bio dovoljno dug za [StairWalk]) - nazad na sprat sa koga je krenuo.
 */
private const val SECOND_FLIGHT_NO_CHANGE_STEPS = FLIGHT_STEPS + 2

// Lift: vožnja se prepoznaje iz akcelerometra ([LiftRideDetector], teren 08.10.2026), a broj spratova iz pomeraja. Do
// 08.10. je pitanje "na koji sprat?" stizalo posle 10 s stajanja na 3 m od lifta - na terenu prerano (dok čeka lift, čim
// uđe), lažno (čekanje bez vožnje, posle vožnje u prizemlju) ili nikako (stavljanje telefona u džep pravi lažne korake -
// tačka se odmakla ~10 m od lifta).

/**
 * Vožnja se pripisuje najbližem liftu na spratu tačke, ako je najviše ovoliko daleko: tačka ume da se odmakne od lifta
 * (lažni koraci pri stavljanju u džep - 08.10.2026 ~10 m). Jezgra sa liftovima u NTP-u su desetinama metara razmaknuta.
 */
private const val LIFT_RIDE_NEAR_M = 15.0

/**
 * Labava vožnja ([LiftRide.relaxed]) samo kad je tačka najviše ovoliko od lifta. Teren 17.11.2026 (NTP L1 I -> P): tačka je za
 * vreme čekanja stajala na čvoru lifta, a lažni "koraci" u kabini su je odneli 2,4 m. PROCENA.
 */
private const val LIFT_RELAXED_NEAR_M = 4.0

/**
 * Visina sprata za broj spratova iz pomeraja vožnje. NTP (08.10.2026, 6 vožnji): 3,5-4,05 m po spratu, P -> V 19,2 m.
 * NB i Kula: ista vrednost je PRETPOSTAVKA (nije mereno).
 */
private const val FLOOR_HEIGHT_M = 3.75

/** Broj spratova (pomeraj / visina sprata) dalji od celog broja od ovoga nije siguran -> pitanje. Na snimcima do 0,16. */
private const val FLOOR_ROUNDING = 0.35

/**
 * Izmereno preko poslednjeg sprata lifta u smeru vožnje do ovoliko spratova -> taj sprat (dalje lift ne ide). Duge vožnje
 * mere više: NTP P -> V 18,9-21,0 m, V -> P do −21,0 m (teren 13.-19.10.2026) = do 0,6 sprata preko. Ceo sprat preko i dalje
 * pita ([lift_beyondLiftFloors_asks]).
 */
private const val LIFT_END_SLACK_FLOORS = 0.75

/**
 * Pitanje "na koji sprat?" posle vožnje liftom [lift] kad broj spratova iz pomeraja nije siguran: [floors] su spratovi
 * do kojih lift ide, bez sprata [fromFloor] na kome je tačka (od najvišeg); [suggested] je sprat najbliži izmerenom.
 */
data class LiftPrompt(val lift: Node, val fromFloor: Int, val floors: List<Int>, val suggested: Int?) {
    val buildingId: String get() = lift.buildingId
}

/** Vožnja liftom u zgradi [buildingId] sa sprata [fromFloor] na [toFloor] (toast). */
data class LiftChange(val buildingId: String, val fromFloor: Int, val toFloor: Int)

/**
 * Pitanje "na koji nivo?" posle prolaza na međupodest bez odredišta ([PdrLocator.levelPrompt]): sa podesta krak vodi na [upper]
 * (tačka je tamo) i na [lower] u zgradi [buildingId]. AMF S1 posle trema iz Kule: prizemlje bočnim krakom naviše ili suteren srednjim
 * naniže.
 */
data class LevelPrompt(val buildingId: String, val upper: Int, val lower: Int)

/** Koraci od pitanja za nivo ([LevelPrompt]) najviše ovoliko - posle toga se pitanje sklanja (odgovor više ne bi pomogao). */
private const val LEVEL_PROMPT_STEPS = 80

/** Šta je vožnja promenila: tačka je na liftu novog sprata, ili sprat nije siguran pa se pita ([PdrLocator.liftPrompt]). */
sealed interface LiftOutcome {
    data class Moved(val change: LiftChange) : LiftOutcome
    data class Ask(val prompt: LiftPrompt) : LiftOutcome
}

// Ispravka smera iz rekalibracije.

/** Najmanji put (i PDR i stvaran) od prethodnog sidra za procenu zakrenutosti smera. */
private const val MIN_BIAS_DISTANCE_M = 10.0

/** Veća razlika dužina znači da je put bio zbrkan (ili pogrešno označen) - smer se ne dira. */
private val BIAS_LENGTH_RATIO = 0.5..2.0

/**
 * PDR put od sidra (zbir koraka kao vektor) mora biti bar ovoliki deo pređenog puta (zbir dužina koraka). Teren 20.10.2026
 * (NTP III): ~190 m hodnikom tamo-nazad, pa "Ovde sam" 19 m od sidra - zbir koraka 11 m (6 % puta), "greška +50°" je naučena
 * u zajedničku ispravku i ostatak dana kvarila smer.
 */
private const val MIN_BIAS_STRAIGHTNESS = 0.5

/** Veća ispravka je verovatno pogrešno označeno mesto. */
private const val MAX_BIAS_CORRECTION_DEG = 90f

/**
 * Zajednička ispravka = prosek ovoliko poslednjih merenja. Jedno merenje promaši i 5-10° (NB 09.10.2026: +4 na 62 m, +12 na
 * 14 m istog dana), a ovoliko ih se skupi za jedan izlazak na teren.
 */
private const val SHARED_BIAS_SAMPLES = 5

// Učenje greške smera iz pravca hodnika (12.10.2026): hod duž hodnika ide njegovim pravcem, pa je prosečna razlika smera
// koraka i pravca ivice greška kompasa koju zajednička ispravka nije pokrila. Analiza promašaja 12.10.2026: greška po danu i
// zgradi −19..+13° uz zajedničku ispravku, rasipanje ~17° po koraku; NB 04.10. +27° (7,5 m), Kula 03.10. ~+30° (tačka
// zaglavljena na prolazu, prelaz u AMF nije okinuo).

/** Uči se tek posle ovoliko uzastopnih koraka duž hodnika istog pravca (tačka napreduje). */
private const val CORRIDOR_RUN_STEPS = 5

/** Korak dalje od ovoliko od pravca hodnika ne uči (skretanje, hol, ulazak u granu). */
private const val CORRIDOR_LEARN_DEG = 35f

/**
 * Ivica kraća od ovoga nema pouzdan pravac (spojnice, vrata). Hodnik NB prizemlja je zato uči samo na dugim ivicama (14 od 20
 * ivica kraće od 3 m - čvorovi naspram vrata). Dužina celog pravog niza ivica umesto jedne ivice je probana (13.10.2026):
 * NB/NTP bolje, ali u replay-u izgubljeni prolaz Kula -> NB, izlazak iz NTP-a i jedan prolaz u Kuli (srednji 4,37 -> 4,54 m).
 */
private const val CORRIDOR_MIN_EDGE_M = 3.0

/** Sitni koraci (zaustavljanje, okretanje u mestu) ne uče. */
private const val CORRIDOR_MIN_STEP_M = 0.5f

/**
 * Deo razlike koji jedan korak prenese u ispravku (~50 koraka do pune vrednosti; rasipanje procene ~2°). Replay svih snimaka
 * sa uključenom ispravkom (12.10.2026): 0,02 - srednji promašaj 4,66 -> 3,94 m, drugo mesto 7 -> 5; 0,05 i 0,1 su lošiji
 * (4,34 i 4,52 m) - brže učenje hvata i hod po holu.
 */
private const val CORRIDOR_GAIN = 0.02f

/** Najveća ispravka iz hodnika (preko toga je verovatno pogrešan hodnik). */
private const val CORRIDOR_MAX_DEG = 30f

/**
 * Ispravka iz hodnika se zaboravlja posle ovoliko vremena bez učenja: greška kompasa se menja tokom dana (09.10.2026: ujutru
 * NTP +13°, uveče NB +16° na drugu stranu - naučenih +9° od jutra je ostalo, prolaz NB -> Kula nije okinuo).
 */
private const val CORRIDOR_FORGET_NS = 20 * 60 * 1_000_000_000L

/**
 * Zgrade povezane iznutra (prolazi, trem, pasarela) dele ispravku iz hodnika; ostale (NTP, MI) imaju svoju - ispravka jedne
 * grupe se pri ulasku u drugu odloži i vrati kad se korisnik vrati. Teren 02.11.2026 popodne: iz NB/AMF/F-a je u NTP doneto
 * +18,5° (tamo je kompas ~18° levo), a NTP-u treba suprotno (~21° desno) - smer u holu je bio 45° pored stvarnog, ulazak na kraj
 * sporednog hodnika (BB750), "Ovde sam" 35 m. Greška u NTP-u je pozitivna na svakom terenu (31.10. +23..+48°, 02.11. +14..+31°).
 */
private val CORRIDOR_SHARED_BUILDINGS = setOf("NB", "AMF", "KULA", "F", "ITC")

private val ROOM_NODE_TYPES = setOf(NodeType.PROSTORIJA, NodeType.VRATA)

/** Pokazivač u pravcu hodnika ([PdrLocator.corridorHeadingOnPlan]): smer do ovoliko od pravca ivice... */
private const val CORRIDOR_POINTER_DEG = 35f

/** ... ivice bar ovolike (kratke ivice su spojnice na raskrsnicama, koso). */
private const val CORRIDOR_POINTER_MIN_M = 1.5

/**
 * Poređenje PDR puta sa stvarnim pri označavanju ("Ovde sam"), od prethodnog sidra na istom spratu. Ispravka smera
 * NIJE trajno rešenje (korisnik, 03.10.2026) - ovo je pre svega merilo koliko smer trenutno promašuje.
 */
sealed interface HeadingCheck {
    /** Put kraći od [MIN_BIAS_DISTANCE_M] - ugao bi bio šum (greška dodira od 2 m na 6 m je ~20°). */
    data class TooShort(val walkedM: Float, val actualM: Float) : HeadingCheck

    /** Ispravka je uključena/isključena usred puta - PDR put je zbir koraka sa dva različita smera. */
    data object Interrupted : HeadingCheck

    /**
     * [errorDeg]: greška smera bez ispravke = PDR smer − stvarni (+ = PDR zakrenut u smeru kazaljke, kao u beleškama
     * sa terena); [residualDeg]: greška uz ispravku koja je važila na tom putu (jednaka [errorDeg] bez ispravke);
     * [lengthRatio]: PDR put / stvarni (dužina koraka). [reliable] = false: dužine se previše razlikuju ili je greška
     * > 90° (zbrkan put ili pogrešno označeno) - ne uči se. [applied]: naučena ispravka važi za dalje korake.
     */
    data class Measured(
        val errorDeg: Float,
        val residualDeg: Float,
        val walkedM: Float,
        val actualM: Float,
        val reliable: Boolean,
        val applied: Boolean,
    ) : HeadingCheck {
        val lengthRatio: Float get() = walkedM / actualM
    }
}

/**
 * Ruta koja odmah silazi krakom u prolaz sa međupodesta sprata [landingAheadFloor] ([PdrLocator.landingAheadFloor]) - vidi
 * [PdrLocator.backtracksToLanding]. Bez stanja lokatora, za računanje rute van glavne niti.
 */
internal fun backtracksToLanding(graph: BuildingGraph, route: Route, landingAheadFloor: Int?): Boolean {
    landingAheadFloor ?: return false
    val (first, second) = route.nodes.takeIf { it.size >= 2 } ?: return false
    return first.floor != landingAheadFloor && second.type == NodeType.PROLAZ && graph.edge(first.id, second.id)?.steps == true
}

/**
 * Gde je korisnik: PDR na planu sprata zgrade (map-matching na graf) ili na kampusu (koraci + GPS), sa
 * prelazima između njih:
 * - kampus -> zgrada: tačka uđe u obris zgrade sa planom blizu njenog ulaza -> čvor ulaza u zgradi;
 * - zgrada -> kampus / druga zgrada: tačka na grafu stigne do kraja hodnika koji je ulaz ili spojni
 *   prolaz i korisnik nastavi napolje -> put prolaza se prelazi koracima, pa sprat/kampus iza njega;
 * - GPS potvrdi da je korisnik napolju (sveže, posle ulaska) -> kampus, iako PDR nije video izlaz.
 *
 * - stepenice: tačka stigne do čvora stepeništa -> koraci su kratki (gazište), tačka ostaje kod stepeništa, a okret
 *   na podestu menja sprat; strana okreta je gore ili dole (stepenište je spirala - [STAIR_UP_TURN], naučeno sa
 *   najnižeg/najvišeg nivoa ili iz ispravke). Hod od stepeništa ka hodniku vraća tačku na graf sprata.
 *
 * - lift: prepoznata vožnja ([LiftRide]) kod lifta -> tačka na liftu sprata izračunatog iz pomeraja ([liftRide]); kad
 *   broj spratova nije siguran, pitanje na koji sprat ([LiftPrompt], [selectLiftFloor]). Koraci dok pitanje čeka se pamte
 *   i ponove od lifta na izabranom spratu.
 *
 * Svako
 * ručno označavanje je i sidro: posle bar [MIN_BIAS_DISTANCE_M] hoda sa istog sprata, razlika između PDR puta
 * i stvarnog puta daje grešku smera; prosek poslednjih merenja je zajednička ispravka (svuda - napolju i u svim
 * zgradama), koja važi za dalje korake ako je uključena ([applyCorrection]) i čuva se ([learnedHeadingErrors]).
 *
 * Pozicije su relativne na plan mesta ([place]); na kampusu je "plan" cela mapa (sever gore).
 */
class PdrLocator(
    graph: BuildingGraph,
    private val campus: CampusData,
    declinationDeg: Float,
    stairPaths: List<StairPath> = emptyList(),
    openAreas: List<OpenArea> = emptyList(),
    spiralPaths: List<SpiralPath> = emptyList(),
) {
    // Graf bez ivica samo za rutu do prolaza koji lociranje drži ravnom vezom ([BuildingGraph.forLocating]; F prizemlje -> pasarela,
    // 09.11.2026): sa njom su se ulazak na krak i izlazak na pasarelu u replay-u menjali na više mesta.
    private val graph = graph.forLocating()

    // Prolaz do koga na spratu vodi samo krak (ivica samo za rutu), a lociranje ga drži ravnom vezom - dno tog kraka, iz celog grafa
    // ([arriveOnLanding]; F prizemlje: pasarela -> dno kraka F-0-S).
    private val flightFeet: Map<String, Node> = graph.passagesByFlight()

    // Krugovi spiralnih stepeništa (Kula) po ključu stepeništa.
    private val spirals: Map<String, SpiralPath> = spiralPaths.associateBy { it.stairKey }

    // Otvoreni prostori (hol) po spratu - za map-matching.
    private val areasByPlace: Map<PdrPlace, List<List<PlanPoint>>> =
        openAreas.groupBy({ PdrPlace(it.buildingId, it.floor) }, { it.polygon })

    var place = PdrPlace(NbPlan.BUILDING_ID)
        private set

    /** Slobodna PDR pozicija (bez lepljenja na graf); null dok nije postavljena. */
    var raw: Offset? = null
        private set

    /** Pozicija na grafu sprata; null na kampusu i u prolazu. */
    var match: MatchedPosition? = null
        private set

    /**
     * Poslednje pouzdano izmerene greške smera (bez ispravke), sa svih mesta. Zajednička ispravka je njihov prosek: greška je
     * na terenu skoro uvek bila istog znaka i slična svuda (+4..+17°: napolju, NB, AMF, NTP; 01.-09.10.2026) - osobina
     * telefona i držanja, ne zgrade. Ranije se učila po zgradi, pa naučena napolju nije važila u NTP-u ("smer baca udesno").
     */
    private val headingErrors = ArrayDeque<Float>()

    /** Zajednička ispravka (prosek [headingErrors]); 0 dok nije merena. */
    private val sharedBias: Float get() = if (headingErrors.isEmpty()) 0f else headingErrors.average().toFloat()

    /** Naučene greške smera (za čuvanje između pokretanja aplikacije), od najstarije. */
    val learnedHeadingErrors: List<Float> get() = headingErrors.toList()

    fun restoreHeadingErrors(errors: List<Float>) {
        headingErrors.clear()
        errors.filter { abs(it) <= MAX_BIAS_CORRECTION_DEG }.takeLast(SHARED_BIAS_SAMPLES).forEach(headingErrors::addLast)
    }

    /**
     * Ispravka smera uključena. Isključena: zakrenutost se i dalje meri i pamti, ali se ne primenjuje - svako
     * označavanje tada pokazuje celu grešku smera. Promena usred puta prekida merenje do sledećeg sidra.
     */
    var applyCorrection: Boolean = true
        set(value) {
            if (field != value && anchor != null && (walkedX != 0.0 || walkedY != 0.0)) pathInterrupted = true
            field = value
        }

    private var pathInterrupted = false

    /**
     * Smer koraka je zamrznut - senzor orijentacije i žiroskop ćute ([PdrSensorSession]). Put od sidra tada ne meri grešku
     * smera (teren 18.10.2026: napolju posle 231 s tišine "greška −34°", naučeno u zajedničku ispravku), a hod hodnikom je ne uči.
     */
    var headingFrozen: Boolean = false
        set(value) {
            if (value && anchor != null) pathInterrupted = true
            if (value) corridorRun = 0
            if (!value) indoorGpsTrack.clear()
            field = value
        }

    /**
     * Ispravka koja se dodaje azimutu (−naučena greška + ispravka iz pravca hodnika; 0 ako je isključena ili još nije
     * naučena) - ista svuda.
     */
    val headingBiasDeg: Float get() = when {
        !applyCorrection -> 0f
        place.isCampus -> -(outdoorErrorDeg ?: sharedBias)
        else -> -sharedBias + corridorBiasDeg
    }

    /** Greška smera napolju naučena iz GPS-a ([learnOutdoorBias]); null dok nije naučena - tada važi zajednička. */
    val outdoorErrorDeg: Float?
        get() = if (outdoorErrors.size < OUTDOOR_MIN_SAMPLES) null else outdoorErrors.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

    private val outdoorErrors = ArrayDeque<Float>()

    // Vreme GPS lokacije na kraju poslednje naučene deonice napolju (sledeća počinje posle nje).
    private var outdoorLearnedNs: Long? = null

    /**
     * Ispravka naučena iz hoda duž hodnika (vidi [CORRIDOR_GAIN]), preko zajedničke - jedna za zgrade povezane iznutra, a NTP i
     * MI svaka svoju ([CORRIDOR_SHARED_BUILDINGS], od 02.11.2026; posebno za svaku zgradu je u replay-u bilo lošije: 3,88 -> 4,46 m
     * srednji promašaj - greška je više osobina telefona i dana). Napolju i dok traje
     * provera posle ulaska ([entryCheck]) se ne primenjuje: napolju GPS drži poziciju, a provera "ušao pa uz zid nazad napolje"
     * je osetljiva na smer (10.10.2026, NTP: sa +6° iz F-bloka nije okinula). Briše je Reset.
     */
    val corridorBiasDeg: Float get() = if (place.isCampus || entryCheck != null) 0f else learnedCorridorBias

    private var learnedCorridorBias = 0f

    // Vreme koraka kad je ispravka iz hodnika poslednji put učena (null: nije učena ili vreme nije poznato).
    private var corridorLearnedNs: Long? = null

    // Grupa zgrada na koju se odnosi ispravka iz hodnika ([CORRIDOR_SHARED_BUILDINGS]; null: još nijedna), i odložene
    // ispravke ostalih grupa (vrednost, vreme učenja).
    private var corridorGroup: String? = null
    private val parkedCorridorBias = HashMap<String, Pair<Float, Long?>>()

    /** U zgradi druge grupe: ispravka iz hodnika te grupe (odložena ili 0); tekuća se odloži. Napolju se grupa ne menja. */
    private fun syncCorridorGroup() {
        if (place.isCampus) return
        val group = if (place.buildingId in CORRIDOR_SHARED_BUILDINGS) "FTN" else place.buildingId
        val current = corridorGroup
        if (group == current) return
        if (current != null) {
            parkedCorridorBias[current] = learnedCorridorBias to corridorLearnedNs
            val (bias, learnedNs) = parkedCorridorBias.remove(group) ?: (0f to null)
            learnedCorridorBias = bias
            corridorLearnedNs = learnedNs
            corridorRun = 0
        }
        corridorGroup = group
    }

    // Hod duž hodnika: pravac (na planu, 0..180) i broj uzastopnih koraka kojima tačka napreduje njime.
    private var corridorAxisDeg: Float? = null
    private var corridorRun = 0

    /** Naučena greška smera (prosek poslednjih merenja, bez ispravke); null dok nije merena. */
    val headingErrorDeg: Float? get() = if (headingErrors.isEmpty()) null else sharedBias

    private val planUp: Map<String, Float> = (INDOOR_BUILDINGS.map { it.buildingId } + CAMPUS_ID)
        .associateWith { planUpMagneticAzimuthDeg(graph.placement(it), declinationDeg) }

    private val matchers = HashMap<PdrPlace, MapMatcher>()

    private fun matcherFor(place: PdrPlace): MapMatcher? =
        if (place.isCampus) null else matchers.getOrPut(place) {
            MapMatcher(graph, place.buildingId, place.floor, areas = areasByPlace[place].orEmpty())
        }

    // Napolju.
    private var varianceM2 = KNOWN_VARIANCE_M2
    private var gpsOutliers = 0

    // "Ovde sam" napolju, a GPS se još nije složio sa tim mestom: koliko je pređeno od tada; null = GPS se koristi ([MARK_TRUST_M]).
    private var markedOutdoors: Double? = null

    // Prva GPS lokacija posle "Ovde sam" napolju bez praćenja ([MARK_GPS_MOVED_M]).
    private var markedFix: GpsFix? = null

    // Koraci napolju od poslednje GPS lokacije koja je povukla tačku (0 = korisnik stoji).
    private var stepsSinceGps = 0

    // Skorašnje GPS lokacije napolju - pravac kretanja dok je smer zamrznut ([gpsCourse]).
    private val gpsTrack = ArrayDeque<GpsFix>()

    // Tačne GPS lokacije napolju poslednjih [GPS_DOOR_WINDOW_NS] - ulazak po GPS-u kroz vrata ([gpsThroughDoor]).
    private val doorFixes = ArrayDeque<GpsFix>()

    // U zgradi, dok je smer zamrznut ([indoorFrozenStep]): GPS lokacije na spratu sa ulazom sa kampusa, i put od ulaska spolja.
    private val indoorGpsTrack = ArrayDeque<GpsFix>()
    private var sinceEntryM = Double.POSITIVE_INFINITY

    // Poslednja GPS lokacija napolju koja je ušla u spajanje sa PDR-om - ulazak duboko u obrisu dok je smer zamrznut.
    private var lastFusedFix: GpsFix? = null

    // Napolju: koraci (vreme, geografski azimut sa ispravkom, primenjena ispravka) za poređenje sa pravcem GPS-a, i od kada
    // se razlikuju ([courseError]).
    private val courseSteps = ArrayDeque<Triple<Long, Double, Float>>()
    private var courseMismatch: Pair<Long, Double>? = null

    /** U zgradi: nov detektor posle svakog sidra, da izlazak potvrde samo lokacije posle ulaska. */
    private var exitDetector: BuildingDetector? = null

    private var stepsSinceChange = MIN_STEPS_BETWEEN_CHANGES

    /** Hod od ulaska u zgradu ili od "Ovde sam" u njoj (beskonačno dok se ne zna - start iz snimka) - [GPS_EXIT_MIN_WALK_M]. */
    private var walkedInsideM = Double.POSITIVE_INFINITY

    // Sidro (poslednje poznato mesto) i zbir PDR koraka od njega, u metrima plana mesta sidra.
    private var anchorPlace: PdrPlace? = null
    private var anchor: PointM? = null

    /** Sidro je ulaz kroz koji kompas greši ([NO_BIAS_ENTRANCES]) - greška smera do sledećeg sidra se meri, ali ne uči. */
    private var anchorDistorted = false
    private var walkedX = 0.0
    private var walkedY = 0.0

    // Zbir dužina koraka od sidra ([MIN_BIAS_STRAIGHTNESS]); koraci ponovljeni iznutra se mogu brojati dvaput - samo strože.
    private var walkedPathM = 0.0

    /** Pozicija pre koraka - za ponavljanje koraka kad se ispravi smer ([WalkingDirection.WalkStep.redoSteps]). */
    private class StepStart(val raw: Offset, val match: MatchedPosition?, val walkedX: Double, val walkedY: Double)

    private val stepStarts = ArrayDeque<StepStart>()

    /**
     * Kraj hodnika ([node]) kroz koji se izlazi, i čvor iza njega ([target]: kraj hodnika druge zgrade ili kampus). [alternatives]:
     * isti spojni prolaz vodi i na druge nivoe druge zgrade (trem Kula -> AMF: podest S1, sa njega -1 ili prizemlje).
     */
    private class Gateway(val node: Node, val target: Node, val alternatives: List<Node> = emptyList(), val viaFlight: Boolean = false)

    /**
     * Cilj prolaza: podrazumevano nivo najbliži spratu sa koga se dolazi; ako je odredište u toj zgradi, nivo odredišta.
     * Teren 16.10.2026: iz Kule kroz trem dva puta pravo niz srednji krak na -1, a tačka je otišla bočnim krakom u prizemlje.
     * Na podestu se po koracima ne vidi kuda je krenuo (12.10. gore bočnim krakom - isti smer i isti znak stepenica).
     */
    private fun targetOf(gate: Gateway): Node {
        val dest = destination?.takeIf { d -> d.buildingId == gate.target.buildingId } ?: return gate.target
        return (listOf(gate.target) + gate.alternatives).minWith(compareBy({ abs(it.floor - dest.floor) }, { it.floor != gate.target.floor }))
    }

    private val gateways: Map<PdrPlace, List<Gateway>> = buildGateways()

    /**
     * Ulaz kampusa ([outside], K-U-...) i čvor zgrade sa planom iza njega; [inward]: jedinični pravac od tog čvora ka
     * hodniku (metri kampusa), null ako ga nema.
     */
    private class Entrance(val outside: Node, val inside: Node, val inward: PointM?)

    /**
     * Ulazak čeka: tačka je bila [remainingM] od ulaza [entrance]; [walkedM] je zbir koraka od tada. [byDirection]: čeka po
     * koracima kroz vrata ([ENTER_STEPS_NEAR_M]) - broji se samo deo koraka ka unutra.
     */
    private class PendingEntry(val entrance: Entrance, val remainingM: Double, val byDirection: Boolean = false) {
        var walkedM = 0.0
    }

    private var pendingEntry: PendingEntry? = null

    /** Posle ulaska sa kampusa: koraci od ulaza (metri kampusa), za proveru da je stvarno ušao ([ENTRY_CHECK_MIN_M]). */
    private class EntryCheck(val entrance: Entrance) {
        val steps = ArrayList<PointM>()
        var walkedM = 0.0

        /** Poslednja tačna lokacija (do [GPS_DOOR_ACCURACY_M]) posle ulaska ([gpsGoesIn]). */
        var gps: GpsFix? = null
    }

    private var entryCheck: EntryCheck? = null

    /** Ulaz kroz koji je ulazak vraćen - ne važi dok se tačka ne odmakne od njega (inače bi odmah opet ušla). */
    private var rejectedEntrance: Node? = null

    /**
     * Zgrada iz koje je ulazak vraćen ([PlaceReason.NIJE_USAO]) i njen ulaz (kampus): korisnik je bio na vratima, pa za nju važi niži
     * prag "duboko u obrisu" ([deepInsideM]) dok je tačka do [REJECTED_DEEP_RADIUS_M] od tog ulaza i dok se mesto ne promeni.
     */
    private var rejectedEntry: Pair<String, Node>? = null

    /**
     * Ulaz kroz koji je korisnik upravo izašao: kroz njega se ponovo ulazi samo po pravcu koraka, ne po tački u obrisu, dok
     * se tačka ne odmakne više od [ENTER_CANCEL_M]. Teren 10.10.2026, NTP: posle izlaska kroz glavni ulaz korisnik je stajao
     * ispred vrata (beleška, sitni koraci), GPS je tačku povukao u obris i 33 s posle izlaska ona je opet "ušla".
     */
    private var exitedEntrance: Node? = null

    /** Uzastopni koraci napolju sa tačkom duboko ([deepInsideM]) u obrisu zgrade sa planom. */
    private var deepSteps = 0

    private val deepInside = HashMap<String, Double>()

    /** Prag "duboko u obrisu" zgrade [b] ([DEEP_INSIDE_M], [DEEP_INSIDE_FRACTION] najveće dubine obrisa, bar [DEEP_INSIDE_MIN_M]). */
    private fun deepInsideM(b: CampusBuilding): Double = deepInside.getOrPut(b.id) {
        (DEEP_INSIDE_FRACTION * b.maxDepthM()).coerceIn(DEEP_INSIDE_MIN_M, DEEP_INSIDE_M)
    }

    /** Poslednji koraci napolju (jedinični pravci, metri kampusa) - za ulazak po pravcu koraka. */
    private val campusSteps = ArrayDeque<PointM>()

    /** Korak napolju: tačka posle njega (metri kampusa), smer i dužina - za ulazak duboko u obrisu ([DEEP_TRAIL_STEPS]). */
    private class TrailStep(val at: PointM, val azimuthDeg: Float, val lengthM: Float, val dx: Double = 0.0, val dy: Double = 0.0)

    private val campusTrail = ArrayDeque<TrailStep>()

    private val entrances: Map<String, List<Entrance>> = graph.nodes
        .filter { it.buildingId == CAMPUS_ID && it.type == NodeType.ULAZ }
        .flatMap { e ->
            graph.neighbors(e.id).map { it.first }.filter { it.isIndoor }.map { inside ->
                val from = graph.position(inside)
                val inward = graph.neighbors(inside.id).map { it.first }
                    .firstOrNull { it.buildingId == inside.buildingId && it.floor == inside.floor }
                    ?.let { graph.position(it) }
                    ?.let { to -> distance(from, to).takeIf { it > 0.1 }?.let { PointM((to.x - from.x) / it, (to.y - from.y) / it) } }
                Entrance(e, inside, inward)
            }
        }
        .groupBy { it.inside.buildingId }

    /**
     * Prolaz u toku, u metrima kampusa: od kraja hodnika [start] do čvora iza njega ([target]). Pređeno se meri
     * u pravcu hodnika ka izlazu ([outward], jedinični) - dugi prolazi (NB - AMF, Kula - AMF) su produžetak
     * hodnika, a kod kratkih (vrata, NB - Kula) se krajevi dve zgrade skoro poklapaju pa pravac do cilja ne znači ništa.
     */
    private class Passage(
        val from: PdrPlace,
        val target: Node,
        val start: PointM,
        val end: PointM,
        val outward: PointM,
        var doneM: Double,
        /** Prolaz sa međupodesta (AMF S1: trem ka Kuli) - hod po stepeništu pre njega, za povratak na međupodest. */
        val resume: Climb? = null,
        /** Niži nivo istog međupodesta ([PassageDescent]) - kad nivo nije izabran po odredištu. */
        val descent: Node? = null,
    ) {
        val lengthM = distance(start, end)

        /** Okret u prolazu (+ u smeru kazaljke) - strana okreta bira krak pri povratku na međupodest. */
        var turned = 0f
        var lastHeading: Float? = null
    }

    private var passage: Passage? = null

    /**
     * Prolaz je stigao na međupodest na nivo najbliži spratu sa koga se dolazi, jer odredište nije u toj zgradi ([targetOf]), a sa
     * podesta krak vodi i na niži nivo ([alt], prolaz tog nivoa). Ako prvi koraci posle dolaska po ubrzanju jasno liče na silazak
     * ([PASSAGE_DESCENT_SCORE], [PASSAGE_DESCENT_STEPS]), tačka prelazi na niži nivo i ti koraci se ponove niz krak. Teren 08.11.2026
     * (Kula P -> trem -> AMF, bez odredišta): korisnik je sa podesta S1 sišao srednjim krakom na −1 i izašao kroz glavni ulaz, a tačka je
     * otišla bočnim krakom u prizemlje i ostala na kraju hodnika ("prešla je na P u AMF, a odatle ne može da izađe"). Sa podesta srednji
     * krak naniže i bočni naviše idu istim pravcem (sever), pa smer ne razlikuje nivoe.
     */
    private class PassageDescent(val alt: Node, val walkedX: Double, val walkedY: Double) {
        val steps = ArrayList<PendingStep>()
        val scores = ArrayList<Float?>()
    }

    private var passageDescent: PassageDescent? = null

    /** Vidi [PassageDescent]; null: korak ide dalje uobičajeno. */
    private fun descendAfterPassage(azimuthDeg: Float, lengthM: Float, timeNs: Long?, stairScore: Float?): PlaceReason? {
        val d = passageDescent ?: return null
        d.steps += PendingStep(azimuthDeg, lengthM, 0, timeNs)
        d.scores += stairScore
        // Prvi korak posle dolaska je često još kraj prolaza (trem se spušta ka podestu - znak je i tamo visok).
        val recent = d.scores.drop(1).takeLast(GAIT_STEPS)
        val median = recent.takeIf { it.size == GAIT_STEPS && it.none { s -> s == null } }?.map { it!! }?.sorted()?.get(GAIT_STEPS / 2)
        if (median == null || median < PASSAGE_DESCENT_SCORE) {
            if (d.steps.size >= PASSAGE_DESCENT_STEPS) passageDescent = null
            return null
        }
        passageDescent = null
        // Silazak prepoznat sam - pitanje za nivo više ne treba.
        clearLevel()
        trace?.invoke("posle prolaza silazak po ubrzanju (${d.steps.size} koraka) - ${d.alt.id}")
        climb = null
        landingClimb = null
        walkedX = d.walkedX
        walkedY = d.walkedY
        var reason = arriveOnLanding(d.alt) ?: return null
        for (s in d.steps) step(s.azimuthDeg, s.lengthM, 0, s.timeNs)?.let { reason = it }
        return reason
    }

    private val stairs: Map<String, Stair> = stairsOf(graph)

    /**
     * Putanje stepeništa sa krakovima po (ključ stepeništa, sprat); može više varijanti (AMF S1: sa podesta levim ili
     * desnim bočnim krakom).
     */
    private val paths: Map<Pair<String, Int>, List<List<PlanPoint>>> =
        stairPaths.groupBy({ it.stairKey to it.floor }, { it.points })

    /**
     * Strana okreta pri penjanju po crtežu krakova (+1 u smeru kazaljke): od kraka naviše ka međupodestu i drugom kraku -
     * ako je ista za sve varijante. NB S i NTP S1-S3: +1 (snimci 05.10.2026 se slažu). Pravo stepenište nema okret.
     */
    private val pathUpTurns: Map<String, Int> = stairPaths.groupBy { it.stairKey }.mapNotNull { (key, list) ->
        list.map { upTurnOf(it.points) }.distinct().singleOrNull()?.takeIf { it != 0 }?.let { key to it }
    }.toMap()

    /** Varijante sa najnižeg sprata sa crtežom - za sprat bez crteža krakova (NB V sprat; isto mesto u zgradi). */
    private val anyPaths: Map<String, List<List<PlanPoint>>> = stairPaths.groupBy { it.stairKey }
        .mapValues { (_, list) -> list.filter { it.floor == list.minOf { p -> p.floor } }.map { it.points } }

    private fun pathsOf(stair: Stair, floor: Int): List<List<PlanPoint>>? = paths[stair.key to floor] ?: anyPaths[stair.key]

    /** Putanja hoda [c] na trenutnom spratu (varijanta [Climb.variant]). */
    private fun pathOf(c: Climb): List<PlanPoint>? = pathsOf(c.stair, place.floor)?.let { it[c.variant.coerceIn(it.indices)] }

    /** Bira varijantu putanje čija je strana okreta pri penjanju [upTurn] (ako je ima). */
    private fun selectVariant(c: Climb, upTurn: Int) {
        val variants = pathsOf(c.stair, place.floor) ?: return
        variants.indexOfFirst { upTurnOf(it) == upTurn }.takeIf { it >= 0 }?.let { c.variant = it }
    }

    /** Naučen smer okreta pri penjanju po stepeništu (+1 u smeru kazaljke, −1 suprotno); važi pre [STAIR_UP_TURN]. */
    private val learnedUpTurns = HashMap<String, Int>()

    /** Naučeni smerovi okreta (za čuvanje između pokretanja aplikacije). */
    val learnedStairTurns: Map<String, Int> get() = learnedUpTurns.toMap()

    fun restoreStairTurns(turns: Map<String, Int>) {
        learnedUpTurns.putAll(turns.filterValues { it == 1 || it == -1 })
    }

    /** Odredište (zgrada i sprat), ako je zadato - kad se smer na stepeništu ne zna, pretpostavlja se ka njemu. */
    var destination: PdrPlace? = null

    /** Poslednja promena sprata na stepeništu; null posle ručnog označavanja ili Reset-a. */
    var lastStairChange: StairChange? = null
        private set

    private var stepsSinceStairChange = 0

    /**
     * Hod po stepeništu [stair]: tačka je na čvoru stepeništa (ili na ivici ka hodniku), [offsetX]/[offsetY] je hod
     * kratkim koracima od čvora (metri plana). [sense]: strana okreta prve promene sprata (0 dok je nije bilo).
     */
    private class Climb(val stair: Stair, val walk: StairWalk, var sense: Int = 0, var changes: Int = 0) {
        var offsetX = 0.0
        var offsetY = 0.0

        // Stepenište sa krakovima ([StairPath]): deo putanje i koliko je pređeno (0..1).
        /** Penje se (putanja od dna kraka naviše) ili silazi (od dna kraka naniže). */
        var up = true
        var part = ClimbPart.FIRST
        var progress = 0.0

        /** Smer kraka kojim se ide (magnetski azimut), dok se ide pravo. */
        var flightHeading: Float? = null
        var lastHeading: Float? = null

        /** Okret od početka podesta (+ u smeru kazaljke). */
        var turned = 0f

        /** Uzastopni koraci pravo (na podestu) / posle kraja kraka. */
        var straight = 0

        /** Najveći okret na međupodestu i uzastopni koraci ka prolazu ([turnedToGate]). */
        var maxTurned = 0f
        var gateTurnSteps = 0

        /** Koraka na drugom kraku; promena sprata u ovom delu hoda. */
        var secondSteps = 0
        var changedInLeg = false

        /** Silazi sa međupodesta u prolaz: ivica (čvor pre prolaza, čvor prolaza). */
        var exitGate: Pair<Node, Node>? = null

        /** Prolaz je pravo ispred kraja prvog kraka ([gateAhead], AMF S1: trem ka Kuli), ne sa strane međupodesta (NB). */
        var exitAhead = false

        /** Posle izlaska na vrata prolaza sa međupodesta ([exitAhead]), pre ulaska u prolaz: okret i broj koraka ([turnAtGate]). */
        var gateTurned = 0f
        var gateSteps = 0

        /** Sišao sa podesta sprata hodom pravo - prošao pored sledećeg kraka, ne ulazi ponovo na ovo stepenište ([leaveStairs]). */
        var walkedPastFloorLanding = false

        /** Varijanta putanje (AMF S1: levi ili desni bočni krak). */
        var variant = 0

        /** Koraci od ulaska u stepenište - ponavljaju se u hodniku ako se pokaže da nije bio na kraku ([OFF_FLIGHT_STEPS]). */
        val steps = mutableListOf<PendingStep>()

        /** Uzastopni koraci prvog kraka dalje od [OFF_FLIGHT_DEG] od smera kraka. */
        var offFlight = 0

        /** Pozicija pri ulasku (tačka na grafu, slobodna pozicija, zbir koraka za merenje smera) - za povratak u hodnik. */
        var entryRaw: Offset? = null
        var entryMatch: MatchedPosition? = null
        var entryWalked = 0.0 to 0.0

        /** Znak stepenica poslednjih koraka ([StairGait.score]; null = ne zna se - džep, nema baze). */
        val scores = ArrayDeque<Float?>()

        /** Silazak: prvi krak je počeo po ubrzanju (dotle je hod po podestu sprata ka kraku - [DESCENT_HOLD_STEPS]). */
        var descentStarted = false
        var heldSteps = 0

        /** Posle očekivanog broja gazišta koraci i dalje liče na stepenice - koliko ih je takvih bilo ([DESCENT_EXTRA_TREADS]). */
        var extraTreads = 0

        /**
         * Dolazak iz prolaza na međupodest ([arriveOnFlight]): smer kraka (magnetski azimut, sa crteža) - koraci okreta ka
         * kraku se ne broje dok smer ne legne na krak (najviše [APPROACH_STEPS]).
         */
        var approach: Float? = null
        var approachSteps = 0

        /**
         * Hod je počeo dolaskom iz prolaza na međupodest ([arriveOnFlight]) - [walk] nema let pre prve promene sprata, pa posle
         * okreta na podestu sprata hod počinje iz početka ([restartWalk]), kao ulazak na krak iz hola tog sprata.
         */
        var fromPassage = false
        var restartWalk = false

        /** Prolaz kojim je stigao (čvor pre prolaza, čvor prolaza) i uzastopni koraci nazad ka njemu ([turnedBack]). */
        var backGate: Pair<Node, Node>? = null
        var backSteps = 0

        /** Prolaz sa strane međupodesta ([sideGateDown]): odakle se ide ka njegovim vratima (međupodest, ne dno kraka). */
        var gateFrom: Offset? = null

        /**
         * Počeo dodirom na kraku ([startTapClimb]): prvi koraci (odstupanje od pravca kraka sa znakom - + u smeru kazaljke, znak
         * ubrzanja) do provere [TAP_CHECK_STEPS].
         */
        var tapCheck: MutableList<Pair<Float, Float?>>? = null

        /** Deo kraka do mesta dodira ([startTapClimb]) - blizu kraja je međupodest ([TAP_LANDING_T]). */
        var tapProgress = 0.0

        /**
         * Dodir na međupodestu, a prvi korak posle njega je već okrenut ka drugom kraku ([landingTurnAfterTap]): potvrda traži i
         * znak ubrzanja ([tapLandingConfirmed]); mesto dodira se vraća ako potvrde nema ([backToCorridor]).
         */
        var tapLanding = false
        var tapPlace: PdrPlace? = null
    }

    /** Delovi putanje kroz stepenište: krak, međupodest, drugi krak (već sprat iznad/ispod), podest sprata ka sledećem kraku. */
    private enum class ClimbPart { FIRST, LANDING, SECOND, FLOOR_LANDING }

    private var climb: Climb? = null

    /** "Ovde sam" na kraku ([TAP_FLIGHT_M]): krak (naviše ili naniže sa sprata), varijanta putanje i deo kraka do dodira. */
    private class TapFlight(val stair: Stair, val variant: Int, val up: Boolean, val t: Double, val timeNs: Long?)

    private var tapFlight: TapFlight? = null

    /** Znak stepenica ([StairGait]) poslednjih [GAIT_STEPS] koraka van stepeništa - za ulazak na krak naniže ([STAIR_ENTER_GAIT_DEG]). */
    private val recentScores = ArrayDeque<Float?>()

    /** Vreme i vrh poslednjih [FLIGHT_ENTER_STEPS] koraka - za ulazak na krak koji je u grafu HOD ivica ([onlyWeakSteps]). */
    private val recentPeaks = ArrayDeque<Pair<Long, Float>>()

    /** Vremena poslednja tri koraka van stepeništa (u zgradi) - ulazak u stepenište samo u hodu ([STAIR_ENTER_MAX_GAP_NS]). */
    private val recentStepNs = ArrayDeque<Long>()

    /** Smer (na planu) poslednjih [OUTER_DOOR_STEPS] koraka u zgradi - za [leaveThroughOuterDoor]. */
    private val recentPlanHeadings = ArrayDeque<Float>()

    private fun gaitDescends(scores: Collection<Float?>): Boolean =
        scores.size >= GAIT_STEPS && scores.count { it != null && it >= DESCENT_START_SCORE } >= GAIT_START_STEPS

    /** Stepenište (ključ, sprat) sa koga se tačka upravo vratila u hodnik ([backToCorridor]). */
    private var offFlightStair: Pair<String, Int>? = null

    /** Silazak vraćen u hodnik ([backToCorridor]): stepenište, sprat i koraci od tada - za [descendAfterBounce]. */
    private class DescentBounce(val stairKey: String, val floor: Int) {
        var steps = 0
    }

    private var descentBounce: DescentBounce? = null

    /** Hod po stepeništu koji se završio pravo u prolaz sa međupodesta ([Climb.exitAhead]) - prolaz ga pamti ([Passage.resume]). */
    private var landingClimb: Climb? = null

    private var stepsSinceStairExit = STAIR_REENTER_STEPS

    /** Dužina poslednjeg koraka kakvu je dao detektor (i na stepeništu - [lastStepM] je tamo gazište). */
    private var walkStepM = 0.8f

    /** Koraci po spratu van stepeništa: let - okret - let blizu stepeništa je hod po stepeništu i kad tačka nije na njemu. */
    private var watch = StairWalk()

    /**
     * Koraci za pun krug spiralnog stepeništa ([spiralNearby]) i mesto posle svakog. Ne briše se pri prolazu u drugu zgradu
     * (isti sprat): prvi krak spirale Kule ide ka prolazu u NB, pa je tačka na prvim stepenicima prošla u NB i nazad (teren
     * 19.10.2026, kula-up), a [watch] se pri svakom prelazu briše - krug se nije video. Uz mesto i znak stepenica koraka
     * ([SPIRAL_LOOP_STAIR_SCORE]).
     */
    private var spiralWatch = StairWalk()
    private val spiralPlaces = ArrayList<Pair<PdrPlace, Float?>>()

    private fun clearSpiral() {
        spiralWatch = StairWalk()
        spiralPlaces.clear()
        spiralStash = null
    }

    /**
     * Koraci za pun krug od pre ulaska na spiralu ([beginSpiral]) - vraćaju se kad se pokaže da nije bio na spirali
     * ([replayAsCorridor]). Teren 22.10.2026, Kula I -> P: tačka je na spiralu ušla tek pri kraju prvog kraka naniže, skretanje
     * ka drugom kraku je proglašeno prilazom (penjanje), pa "nije na spirali" - a ulazak je obrisao ~200° okreta od prilaza, pa
     * ni pun krug (~400° do prizemlja) nije promenio sprat.
     */
    private var spiralStash: Pair<StairWalk, List<Pair<PdrPlace, Float?>>>? = null

    private fun stashSpiral() {
        if (spiralStash == null) spiralStash = spiralWatch to spiralPlaces.toList()
        spiralWatch = StairWalk()
        spiralPlaces.clear()
    }

    private fun restoreSpiral() {
        val (walk, places) = spiralStash ?: return clearSpiral()
        spiralWatch = walk
        spiralPlaces.clear()
        spiralPlaces += places
        spiralStash = null
    }

    /** Okret posle sprata iz punog kruga ([SPIRAL_CARRY_DEG]): [turn] u smeru tog kruga, od kraja kruga (360°). */
    private class SpiralCarry(val stair: Stair, val sense: Int, var floor: Int, var turn: Float, var lastHeading: Float) {
        var maxTurn = maxOf(turn, 0f)
        var steps = 0
        var runHeading = lastHeading
        var run = 1

        // Koraci posle najvećeg okreta (izlazak sa stepeništa) - ponove se kao hod sa novog sprata.
        val afterMax = ArrayList<PendingStep>()
    }

    private var spiralCarry: SpiralCarry? = null

    private fun carrySpiral(c: SpiralCarry, azimuthDeg: Float, lengthM: Float, timeNs: Long?): PlaceReason? {
        val heading = headingOnPlan(azimuthDeg)
        c.turn += angleDiffDeg(heading, c.lastHeading) * c.sense
        c.lastHeading = heading
        c.steps++
        if (abs(angleDiffDeg(heading, c.runHeading)) > RUN_DEG) {
            c.runHeading = heading
            c.run = 1
        } else {
            c.run++
        }
        if (c.turn > c.maxTurn) {
            c.maxTurn = c.turn
            c.afterMax.clear()
        } else {
            c.afterMax += PendingStep(azimuthDeg, lengthM, 0, timeNs)
        }
        val dir = if (c.sense == SPIRAL_STAIRS.getValue(c.stair.key)) 1 else -1
        if (c.turn >= SPIRAL_TURN_DEG) {
            // Još jedan pun krug bez izlaska: sprat dalje.
            val node = c.stair.nodes[c.floor + dir] ?: run { spiralCarry = null; return null }
            trace?.invoke("stepenište ${c.stair.key}: još jedan krug -> sprat ${c.floor + dir}")
            val from = c.floor
            c.floor += dir
            c.turn -= 360f
            c.maxTurn = maxOf(c.turn, 0f)
            c.steps = 0
            c.afterMax.clear()
            moveTo(node)
            spiralCarry = c
            lastStairChange = StairChange(c.stair.key, c.stair.buildingId, from, c.floor, c.sense, guessed = false)
            stepsSinceStairChange = 0
            stepsSinceStairExit = 0
            offFlightStair = c.stair.key to c.floor
            return PlaceReason.STEPENICE
        }
        if (c.maxTurn - c.turn <= SPIRAL_BACK_DEG && c.run <= SPIRAL_MAX_RUN && c.steps <= SPIRAL_MAX_STEPS) return null
        spiralCarry = null
        if (c.maxTurn < SPIRAL_CARRY_DEG) return null
        val node = c.stair.nodes[c.floor + dir] ?: return null
        trace?.invoke("stepenište ${c.stair.key}: izlazak posle ${c.maxTurn.toInt()}° - sprat ${c.floor + dir}")
        val from = c.floor
        moveTo(node)
        lastStairChange = StairChange(c.stair.key, c.stair.buildingId, from, from + dir, c.sense, guessed = false)
        stepsSinceStairChange = 0
        stepsSinceStairExit = 0
        offFlightStair = c.stair.key to from + dir
        clearSpiral()
        for (s in c.afterMax.toList()) step(s.azimuthDeg, s.lengthM, 0, s.timeNs)
        return PlaceReason.STEPENICE
    }

    private fun trackSpiral(azimuthDeg: Float, redo: Int, timeNs: Long?, at: PointM, stairScore: Float?) {
        if (spiralPlaces.lastOrNull()?.first?.floor?.let { it != place.floor } == true) clearSpiral()
        val r = min(redo, spiralPlaces.size)
        repeat(r) { spiralPlaces.removeAt(spiralPlaces.size - 1) }
        spiralWatch.step(azimuthDeg, redo, timeNs, at)
        repeat(r + 1) { spiralPlaces += place to stairScore }
        spiralWatch.trim(WATCH_STEPS)
        while (spiralPlaces.size > WATCH_STEPS) spiralPlaces.removeAt(0)
    }

    /**
     * Koliko je poslednji korak stvarno prešao (m): na stepeništu samo gazište. Kad se let prepozna tek posle okreta
     * ([stairTurnNearby]), u ovom koraku se oduzima višak već brojanih koraka leta (zbir za "Pređeno" ostaje tačan).
     */
    var lastStepM = 0f
        private set

    /** Liftovi po spratu zgrade. */
    private val lifts: Map<PdrPlace, List<Node>> = graph.nodes
        .filter { it.type == NodeType.LIFT && it.isIndoor }
        .groupBy { it.place }

    /** Pitanje za lift čeka odgovor; null = nema pitanja. */
    var liftPrompt: LiftPrompt? = null
        private set

    /** Koraci od pitanja za lift (ponavljaju se od lifta na izabranom spratu). */
    private class PendingStep(val azimuthDeg: Float, val lengthM: Float, val redoSteps: Int, val timeNs: Long?)

    private val liftSteps = mutableListOf<PendingStep>()

    /**
     * Pitanje za nivo posle prolaza na međupodest čeka odgovor ([LevelPrompt]); null = nema pitanja. Teren 09.11.2026 popodne (k-trem):
     * iz Kule kroz trem bez odredišta pravo niz srednji krak S1 na −1, a tačka je otišla bočnim krakom u prizemlje ("bode oči"). Nivoi
     * se tu ne razlikuju ni po pravcu hoda ni po mapi (vidi CLAUDE.md "Šta nije radilo": "pravo napred", dve pretpostavke), a znak
     * stepenica ([PassageDescent]) je ponekad slab - korisnik bira (korisnik: "Oba, prvo pitanje na ekranu").
     */
    var levelPrompt: LevelPrompt? = null
        private set

    /** Pitanje za nivo: dolazak ([main] - tačka je tu, [alt] - niži nivo), PDR put pri dolasku i koraci od tada. */
    private class LevelChoice(val main: Node, val alt: Node, val walkedX: Double, val walkedY: Double) {
        val steps = ArrayList<PendingStep>()
    }

    private var levelChoice: LevelChoice? = null

    /**
     * Na stepeništu ili do [STAIR_DIRECTION_NEAR_M] od njega (tačka na grafu, inače slobodna pozicija) - za
     * [WalkingDirection.nearStairs]. Okret na podestu se prepoznaje tek posle prvog leta, pa se gleda i blizina.
     */
    val nearStairs: Boolean
        get() {
            if (climb != null || spiralWalk != null) return true
            if (place.isCampus || passage != null) return false
            val p = match?.let { Offset(it.shownX, it.shownY) } ?: raw ?: return false
            val here = local(p.x, p.y)
            return stairs.values.any { stair ->
                stair.buildingId == place.buildingId &&
                    stair.nodesOn(place.floor).any { distance(local(it.x, it.y), here) <= STAIR_DIRECTION_NEAR_M }
            }
        }

    /** Tačka je na stepeništu (hod po kraku/podestu) - [WalkingDirection.onStairs]. */
    val onStairs: Boolean get() = climb != null || spiralWalk != null

    /**
     * Čvorovi od kojih ruta kreće dok je tačka na stepeništu ili u prolazu između zgrada (ruta od najboljeg), a ne od
     * najbližeg čvora - on je često iza korisnika. Prazno: ruta od pozicije.
     * - Stepenište, kad se zna kuda ide: čvor stepeništa ka kome ide (dolazak na sprat posle promene u ovom kraku, inače na
     *   sledećem spratu). Teren 29.10.2026: "tačka uvek čudno pokazuje na stepenicama, sugeriše povratak nazad". Smer se ne
     *   zna kod stepeništa bez crteža krakova pre prve promene sprata i na spirali.
     * - Na kraku do međupodesta sa prolazom (NB I -> stakleni prolaz ka Amfiteatrima, AMF S1 -> trem ka Kuli) i dno tog
     *   kraka (ruta niz/uz krak do podesta, pa u prolaz - korisnik je na toj liniji). Teren 30.10.2026 popodne (106 -> A2): na
     *   kraku naniže ruta je kretala od dna stepeništa u prizemlju - "Uz stepenice do podesta" - i korisnik je sišao u
     *   prizemlje, pa se vratio na podest.
     * - Prolaz između zgrada: kraj prolaza ka kome ide. Teren 30.10.2026 popodne (trem AMF -> Kula): u prvoj polovini prolaza
     *   (još plan AMF-a) ruta se crtala od tačke nazad do vrha S1.
     */
    fun routeStarts(): List<Node> {
        passage?.let { return listOf(it.target) }
        val c = climb ?: return emptyList()
        val flights = pathOf(c) != null
        val dir = when {
            flights -> if (c.up) 1 else -1
            c.changes > 0 -> lastStairChange?.takeIf { it.stairKey == c.stair.key }?.let { it.toFloor - it.fromFloor } ?: return emptyList()
            else -> return emptyList()
        }.sign
        val floor = if (!flights || c.changedInLeg) place.floor else place.floor + dir
        val ahead = if (dir > 0) c.stair.downNodes[floor] ?: c.stair.nodes[floor] else c.stair.nodes[floor] ?: c.stair.downNodes[floor]
        // Međupodest je još ispred: prvi krak sa ovog sprata (pre okreta na međupodestu).
        val landing = if (flights && !c.changedInLeg && (c.part == ClimbPart.FIRST || c.part == ClimbPart.LANDING)) {
            val foot = if (c.up) c.stair.nodes[place.floor] else c.stair.downNodes[place.floor]
            val beyond = foot?.let { f ->
                graph.neighbors(f.id).firstOrNull { (n, type) ->
                    type == EdgeType.HOD && n.type != NodeType.STEPENISTE && graph.edge(f.id, n.id)?.steps == true
                }?.first
            } ?: if (c.up) gateBesideLanding(c) else null
            // Već na međupodestu (kraj kraka ili okret): ruta od mesta preko kraka (pasarela, podest), ne nazad uz krak.
            // Teren 02.11.2026, F I sprat: tačka na kraju kraka naniže, ruta do Amfiteatara je kretala od vrha kraka.
            if (beyond == null) null else if (c.part == ClimbPart.LANDING || c.progress >= 1.0) beyond else foot
        } else {
            null
        }
        return listOfNotNull(ahead, landing)
    }

    /**
     * Penjanje: prolaz ovog sprata pored međupodesta (do [LANDING_BESIDE_GATE_M] od kraja prvog kraka) do koga lokator nema ivicu - F
     * prizemlje: krak do pasarele je ivica samo za rutu (lokator dobija graf bez nje). Za [routeStarts]: teren 12.11.2026 (F 010 ->
     * Skriptarnica) je na kraku naviše jedini start bio sledeći sprat.
     */
    private fun gateBesideLanding(c: Climb): Node? {
        val path = pathOf(c) ?: return null
        val turn = local(path[1].x, path[1].y)
        return gateways[place].orEmpty().filter { !it.viaFlight }.map { it.node }
            .filter { distance(turn, local(it.x, it.y)) <= LANDING_BESIDE_GATE_M }
            .minByOrNull { distance(turn, local(it.x, it.y)) }
    }

    /**
     * Ruta od čvora sledećeg sprata ([routeStarts]) koja odmah silazi krakom u prolaz sa međupodesta, a taj međupodest je još ispred
     * korisnika (prvi krak ovog sprata) - nemoguć put "gore, pa nazad dole na isti podest". Teren 12.11.2026 (F 010 -> Skriptarnica):
     * na kraku naviše iz prizemlja ruta je kretala sa I sprata - "Niz stepenice do podesta · pa desno u prolaz" ("aplikacija mi je rekla
     * da idem na F-blok I"), jer je put od dna kraka naniže I sprata do pasarele isto dug kao put sa prizemlja uz krak.
     */
    fun backtracksToLanding(route: Route): Boolean = backtracksToLanding(graph, route, landingAheadFloor())

    /**
     * Sprat čiji je međupodest još ispred korisnika (prvi krak sa njega, pre okreta) - za [backtracksToLanding]; null - nije tako. Ruta na
     * Mapi se računa van glavne niti (29.11.2026), pa se stanje lokatora uzima unapred.
     */
    fun landingAheadFloor(): Int? {
        val c = climb ?: return null
        if (pathOf(c) == null || c.changedInLeg || (c.part != ClimbPart.FIRST && c.part != ClimbPart.LANDING)) return null
        return place.floor
    }

    /** Smer za prikaz, u odnosu na "gore" plana mesta. */
    fun headingOnPlan(azimuthDeg: Float): Float = normalizeDeg(azimuthDeg + headingBiasDeg - planUp.getValue(place.buildingId))

    /**
     * Pravac hodnika na kome je tačka, u smeru [planHeadingDeg] (smer na planu), ako je smer do [CORRIDOR_POINTER_DEG] od
     * pravca ivice hodnik - hodnik (bar [CORRIDOR_POINTER_MIN_M]); inače null. Za pokazivač dok se hoda (teren 17.10.2026:
     * "neprecizan smer pokazivača" - posle ispravke je smer koraka u hodniku u proseku 2-7° pored, a pojedinačno ±16°;
     * tačka je zalepljena za hodnik, a pokazivač se klatio).
     */
    fun corridorHeadingOnPlan(planHeadingDeg: Float): Float? {
        if (place.isCampus || climb != null || spiralWalk != null || passage != null) return null
        val point = match?.point ?: return null
        if (point.from.type != NodeType.HODNIK || point.to.type != NodeType.HODNIK) return null
        val a = local(point.from.x, point.from.y)
        val b = local(point.to.x, point.to.y)
        if (distance(a, b) < CORRIDOR_POINTER_MIN_M) return null
        val axis = azimuthOf(b.x - a.x, b.y - a.y)
        val d = abs(angleDiffDeg(planHeadingDeg, axis))
        return when {
            d <= CORRIDOR_POINTER_DEG -> normalizeDeg(axis)
            d >= 180 - CORRIDOR_POINTER_DEG -> normalizeDeg(axis + 180)
            else -> null
        }
    }

    /**
     * Korisnik je označio gde je ([point] na planu [place]) - start ili rekalibracija. Vraća poređenje puta od
     * prethodnog sidra; null ako sidro nije na istom spratu (start, stepenice, prolaz). Pouzdano izmerena greška
     * se pamti kao zakrenutost zgrade (primenjuje se ako je [applyCorrection]). [measure] = false: samo pozicija, bez
     * merenja smera i učenja (replay: START red snimka nije označavanje). [learnHeading] = false: kao označavanje (i ispravka
     * sprata), ali bez merenja i učenja greške smera - izbor prostorije pored sebe ([PlaceReason.SALA]) nije tačno mesto.
     */
    fun setPosition(
        place: PdrPlace,
        point: Offset,
        measure: Boolean = true,
        timeNs: Long? = null,
        learnHeading: Boolean = true,
    ): HeadingCheck? {
        // Označio je gde je - pitanje za lift i za nivo (ako čeka) više ne važi.
        clearLift()
        clearLevel()
        exitedEntrance = null
        val climbing = climb
        if (!measure) {
            lastStairChange = null
            clearSpiral()
            setAnchor(place, point)
            markTapFlight(point, timeNs, climbing)
            varianceM2 = KNOWN_VARIANCE_M2
            return null
        }
        learnStairTurn(place)
        clearSpiral()
        val check = if (learnHeading) checkHeading(place, point) else null
        if (check is HeadingCheck.Measured && check.reliable) {
            headingErrors.addLast(angleDiffDeg(check.errorDeg, 0f))
            if (headingErrors.size > SHARED_BIAS_SAMPLES) headingErrors.removeFirst()
        }
        setAnchor(place, point)
        markTapFlight(point, timeNs, climbing)
        if (!place.isCampus) walkedInsideM = 0.0
        else {
            markedOutdoors = 0.0
            gpsTrack.clear()
            doorFixes.clear()
        }
        varianceM2 = KNOWN_VARIANCE_M2
        return check
    }

    /**
     * Dodir na kraku ([TAP_FLIGHT_M]) u trenutku [timeNs] (sat koraka): tačka ostaje na kraku (ne na najbližoj ivici grafa)
     * do prvog koraka posle dodira ([startTapClimb]).
     */
    private fun markTapFlight(point: Offset, timeNs: Long?, climbing: Climb?) {
        tapFlight = flightAt(point, timeNs) ?: landingAt(point, timeNs, climbing)
        if (tapFlight != null) match = null
    }

    /**
     * Dodir na međupodestu (deo putanje između krakova, do [TAP_FLIGHT_M]): kao dodir na kraju prvog kraka ([TapFlight.t] 1).
     * Na planu sprata se međupodest naviše i naniže poklapaju, pa smer daje hod po stepeništu koji je trajao pri dodiru
     * ([climbing]), inače sprat odredišta u istoj zgradi; bez toga dodir nije na stepeništu. Teren 01.12.2026 popodne (ITC
     * III -> II, ka ITC 003): tri dodira na sredini međupodesta (krakovi su 0,8 m levo i desno) - [flightAt] ih ne vidi
     * (kraj kraka je iza [TAP_FLIGHT_MAX_T]), tačka je padala na vrata toaleta III.
     */
    private fun landingAt(point: Offset, timeNs: Long?, climbing: Climb?): TapFlight? {
        if (place.isCampus) return null
        val here = local(point.x, point.y)
        var best: TapFlight? = null
        var bestM = TAP_FLIGHT_M
        for (stair in stairs.values) {
            if (stair.buildingId != place.buildingId || stair.key in SPIRAL_STAIRS) continue
            val up = climbing?.takeIf { it.stair.key == stair.key }?.up
                ?: destination?.takeIf { it.buildingId == stair.buildingId && it.floor != place.floor }?.let { it.floor > place.floor }
                ?: continue
            if ((place.floor + if (up) 1 else -1) !in stair.nodes) continue
            val variants = pathsOf(stair, place.floor) ?: continue
            variants.forEachIndexed { i, p ->
                if (p.size != 4 || isStraight(p)) return@forEachIndexed
                val a = local(p[1].x, p[1].y)
                val b = local(p[2].x, p[2].y)
                val len2 = (b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y)
                if (len2 <= 0.0) return@forEachIndexed
                val t = (((here.x - a.x) * (b.x - a.x) + (here.y - a.y) * (b.y - a.y)) / len2).coerceIn(0.0, 1.0)
                val d = distance(here, PointM(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y)))
                if (d <= bestM) {
                    bestM = d
                    best = TapFlight(stair, i, up, 1.0, timeNs)
                }
            }
        }
        return best
    }

    /** Najbliži krak stepeništa (sa crtežom krakova) pod dodirom [point] na planu sprata tačke; null ako nije na kraku. */
    private fun flightAt(point: Offset, timeNs: Long?): TapFlight? {
        if (place.isCampus) return null
        val here = local(point.x, point.y)
        var best: TapFlight? = null
        var bestM = TAP_FLIGHT_M
        for (stair in stairs.values) {
            if (stair.buildingId != place.buildingId || stair.key in SPIRAL_STAIRS) continue
            val variants = pathsOf(stair, place.floor) ?: continue
            variants.forEachIndexed { i, p ->
                if (isStraight(p)) return@forEachIndexed
                for (up in listOf(true, false)) {
                    // Krak naviše vodi na sprat iznad, naniže na sprat ispod - samo ako stepenište tamo ide.
                    if ((place.floor + if (up) 1 else -1) !in stair.nodes) continue
                    val a = (if (up) p[0] else p[3]).let { local(it.x, it.y) }
                    val b = (if (up) p[1] else p[2]).let { local(it.x, it.y) }
                    val len2 = (b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y)
                    if (len2 <= 0.0) continue
                    val t = ((here.x - a.x) * (b.x - a.x) + (here.y - a.y) * (b.y - a.y)) / len2
                    if (t < TAP_FLIGHT_MIN_T || t > TAP_FLIGHT_MAX_T) continue
                    val d = distance(here, PointM(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y)))
                    if (d <= bestM) {
                        bestM = d
                        best = TapFlight(stair, i, up, t, timeNs)
                    }
                }
            }
        }
        return best
    }

    /**
     * Prvi korak posle dodira na kraku ([tapFlight]): pravcem kraka od sprata (do [TAP_FLIGHT_DEG]) -> hod po stepeništu od
     * mesta dodira, kao da je ušao na dnu kraka (deo kraka do dodira su pređeni koraci istog smera, pa promena sprata ide
     * kao i inače - let, okret, let). Ka spratu (sa kraka silazi na sprat) -> false, tačka na graf kao i ranije. Dodir na
     * međupodestu, a korak već okrenut na stranu drugog kraka ([landingTurnAfterTap]) -> takođe hod po stepeništu.
     */
    private fun startTapClimb(tap: TapFlight, azimuthDeg: Float, timeNs: Long?): Boolean {
        val raw = raw ?: return false
        val p = pathsOf(tap.stair, place.floor)?.getOrNull(tap.variant) ?: return false
        val a = (if (tap.up) p[0] else p[3]).let { local(it.x, it.y) }
        val b = (if (tap.up) p[1] else p[2]).let { local(it.x, it.y) }
        val flightDeg = azimuthOf(b.x - a.x, b.y - a.y)
        val off = angleDiffDeg(headingOnPlan(azimuthDeg), flightDeg)
        val onLanding = abs(off) > TAP_FLIGHT_DEG
        if (onLanding && !landingTurnAfterTap(tap, p, off)) return false
        // Okrenut na međupodestu: koraci do dodira su išli krakom (inače [StairWalk] ne bi video okret ka drugom kraku).
        val flightAzimuth = if (onLanding) normalizeDeg(flightDeg - headingBiasDeg + planUp.getValue(place.buildingId)) else azimuthDeg
        val c = Climb(tap.stair, StairWalk()).apply {
            up = tap.up
            variant = tap.variant
            descentStarted = true
            flightHeading = flightAzimuth
            lastHeading = flightAzimuth
            entryRaw = raw
            entryMatch = matcherFor(place)?.start(raw.x, raw.y)
            entryWalked = walkedX to walkedY
            tapCheck = mutableListOf()
            tapLanding = onLanding
            tapPlace = place
        }
        val treads = treads(c)
        val done = Math.round(tap.t * treads).toInt().coerceIn(1, maxOf(1, treads - 1))
        c.progress = done.toDouble() / treads
        c.tapProgress = c.progress
        // Okrenut stojeći na međupodestu: [StairWalk] traži okret odhodan kroz bar dva koraka - dodaju se koraci okreta od pravca
        // kraka do prvog koraka (na stranu međupodesta).
        val turnSteps = if (onLanding) TAP_LANDING_TURN_STEPS else 0
        for (i in done downTo 1) {
            c.walk.step(flightAzimuth, 0, timeNs?.minus((i + turnSteps) * TAP_STEP_NS))
            if (i == done) c.walk.markStairStart()
        }
        for (j in 1..turnSteps) {
            c.walk.step(normalizeDeg(flightAzimuth + off * j / (turnSteps + 1)), 0, timeNs?.minus((turnSteps + 1 - j) * TAP_STEP_NS))
        }
        trace?.invoke(
            String.format(
                Locale.ROOT, "stepenište %s: Ovde sam na %s (%s, krak %.2f)", tap.stair.key, if (onLanding) "međupodestu" else "kraku",
                if (tap.up) "gore" else "dole", c.progress,
            ),
        )
        climb = c
        watch = StairWalk()
        stepStarts.clear()
        return true
    }

    /**
     * Dodir blizu kraja kraka ([TAP_LANDING_T] - međupodest), a prvi korak posle njega je od pravca kraka odstupio za [offDeg]
     * (više od [TAP_FLIGHT_DEG]) na stranu međupodesta: korisnik se na podestu već okrenuo ka drugom kraku. Teren 01.12.2026
     * popodne (ITC III -> II): "Ovde sam" na kraju kraka naniže pa prvi korak 335° (krak 180°, drugi krak 0°) - dodir je odbačen,
     * tačka je pala na vrata toaleta, a korisnik je sišao na II. Isto i nazad uz isti krak (okret je ista strana), pa
     * [tapLandingConfirmed] traži i znak ubrzanja.
     */
    private fun landingTurnAfterTap(tap: TapFlight, path: List<PlanPoint>, offDeg: Float): Boolean {
        if (tap.t < TAP_LANDING_T || path.size != 4 || isStraight(path)) return false
        val p = (if (tap.up) path else path.reversed()).map { local(it.x, it.y) }
        val first = azimuthOf(p[1].x - p[0].x, p[1].y - p[0].y)
        val side = angleDiffDeg(azimuthOf(p[2].x - p[1].x, p[2].y - p[1].y), first)
        return offDeg * side > 0f
    }

    /**
     * Ispravka kakvu je telefon imao ([headingBiasDeg]; replay: START red nosi primenjenu ispravku, od 17.10.2026 i deo iz
     * hodnika [corridorDeg]). Snimci bez njega: ceo [deg] postaje zajednička, a iz hodnika 0 - i telefon je posle
     * ubijanja procesa (17.10.2026, NTP) krenuo bez nje, a replay ju je nosio iz prethodnog snimka (pa sabirao dvaput).
     * [outside]: START je bio napolju - tamo se deo iz hodnika ne primenjuje, pa nije u [deg].
     */
    internal fun restoreBias(deg: Float, corridorDeg: Float = 0f, outside: Boolean = false) {
        headingErrors.clear()
        headingErrors.addLast(-(deg - if (outside) 0f else corridorDeg))
        learnedCorridorBias = corridorDeg
        corridorLearnedNs = lastStepNs.takeIf { corridorDeg != 0f }
        corridorGroup = null
        parkedCorridorBias.clear()
    }

    /** Ispravka naučena iz hodnika, i kad se trenutno ne primenjuje (napolju) - za snimak. */
    internal val learnedCorridorBiasDeg: Float get() = learnedCorridorBias

    /** Start napolju sa GPS lokacije. */
    fun startFromGps(fix: GpsFix) {
        clearLift()
        setAnchor(PdrPlace.CAMPUS, relative(PdrPlace.CAMPUS, fix.point))
        varianceM2 = (fix.accuracyM * fix.accuracyM).toDouble()
    }

    /**
     * Novo praćenje: koraci od pre se ne ponavljaju, a ni let stepeništa se ne nastavlja (replay: lažna promena posle
     * Start-a).
     */
    fun clearRedo() {
        stepStarts.clear()
        watch = StairWalk()
        clearSpiral()
        clearLift()
    }

    /**
     * Briše poziciju; mesto ostaje (za prikaz). Naučena ispravka smera ostaje - osobina telefona i držanja, ne jednog
     * praćenja (kao strana okreta na stepeništu).
     */
    fun reset() {
        raw = null
        match = null
        passage = null
        passageDescent = null
        anchor = null
        anchorPlace = null
        exitDetector = null
        rejectedEntrance = null
        rejectedEntry = null
        exitedEntrance = null
        learnedCorridorBias = 0f
        corridorLearnedNs = null
        corridorGroup = null
        parkedCorridorBias.clear()
        corridorRun = 0
        outdoorErrors.clear()
        outdoorLearnedNs = null
        stepStarts.clear()
        climb = null
        tapFlight = null
        spiralWalk = null
        offFlightStair = null
        watch = StairWalk()
        lastStairChange = null
        clearLift()
        clearLevel()
    }

    /**
     * Prepoznata vožnja liftom ([LiftRideDetector]): najbliži lift na spratu tačke (u zgradi, van prolaza, najviše
     * [LIFT_RIDE_NEAR_M]) i broj spratova iz pomeraja. Siguran broj, a lift ide do tog sprata -> tačka na liftu tog sprata
     * ([LiftOutcome.Moved]); inače pitanje ([LiftOutcome.Ask], sa spratom najbližim izmerenom). null: nije kod lifta (ili
     * pitanje već čeka).
     */
    fun liftRide(ride: LiftRide): LiftOutcome? {
        if (liftPrompt != null) return null
        val raw = raw ?: return null
        if (passage != null || spiralWalk != null || place.isCampus) return null
        val here = match?.let { local(it.shownX, it.shownY) } ?: local(raw.x, raw.y)
        // Labava vožnja ([LiftRide.relaxed]) samo tik uz lift.
        val near = if (ride.relaxed) LIFT_RELAXED_NEAR_M else LIFT_RIDE_NEAR_M
        val lift = lifts[place].orEmpty()
            .minByOrNull { distance(local(it.x, it.y), here) }
            ?.takeIf { distance(local(it.x, it.y), here) <= near }
            ?: return null
        val targets = graph.neighbors(lift.id)
            .filter { (other, type) -> type == EdgeType.LIFT && other.buildingId == lift.buildingId }
            .associate { it.first.floor to it.first }
        if (targets.isEmpty()) return null
        val from = place.floor
        val measured = ride.heightM / FLOOR_HEIGHT_M
        var floors = Math.round(measured).toInt()
        // Malo preko poslednjeg sprata lifta u smeru vožnje -> taj sprat (dalje lift ne ide). Teren 13.10.2026, NTP V -> P:
        // −20,3 m = 5,4 sprata; 19.10.2026 P -> V +21,0 m i V -> P −20,9 m = 5,6 sprata - oba puta pitanje.
        val end = (if (ride.up) targets.keys.maxOrNull() else targets.keys.minOrNull())
        if (end != null && end != from && (if (ride.up) from + measured > end else from + measured < end) &&
            abs(from + measured - end) <= LIFT_END_SLACK_FLOORS) {
            floors = end - from
        }
        val target = targets[from + floors]
        if (floors != 0 && (abs(measured - floors) <= FLOOR_ROUNDING || from + floors == end) && target != null) {
            liftSteps.clear()
            lastStairChange = null
            moveTo(target)
            return LiftOutcome.Moved(LiftChange(lift.buildingId, from, target.floor))
        }
        // Nesigurno: predlog je sprat najbliži izmerenom, u smeru vožnje.
        val suggested = targets.keys.filter { if (ride.up) it > from else it < from }.minByOrNull { abs(it - (from + measured)) }
        liftSteps.clear()
        val prompt = LiftPrompt(lift, from, targets.keys.sortedDescending(), suggested)
        liftPrompt = prompt
        return LiftOutcome.Ask(prompt)
    }

    /**
     * Odgovor na pitanje za lift: tačka na liftu na spratu [floor], pa se ponove koraci napravljeni dok je pitanje čekalo
     * (izašao iz lifta i hodao pre nego što je odgovorio). Vraća [PlaceReason.LIFT]; null ako pitanja nema.
     */
    fun selectLiftFloor(floor: Int): PlaceReason? {
        val prompt = liftPrompt ?: return null
        val target = graph.neighbors(prompt.lift.id)
            .firstOrNull { (other, type) -> type == EdgeType.LIFT && other.floor == floor }?.first
            ?: return null
        val pending = liftSteps.toList()
        liftPrompt = null
        liftSteps.clear()
        lastStairChange = null
        moveTo(target)
        for (s in pending) step(s.azimuthDeg, s.lengthM, s.redoSteps, s.timeNs)
        return PlaceReason.LIFT
    }

    /** "Nisam u liftu": pitanje se sklanja, tačka ostaje gde je. */
    fun dismissLift() {
        liftPrompt = null
        liftSteps.clear()
    }

    private fun clearLift() {
        liftPrompt = null
        liftSteps.clear()
    }

    /**
     * Odgovor na pitanje za nivo ([LevelPrompt]): niži nivo -> tačka sa podesta niz krak (kao [descendAfterPassage]) i ponove se
     * koraci od dolaska; viši (tačka je već tu) -> pitanje se sklanja i silazak po znaku stepenica se više ne čeka. null: pitanja
     * nema ili tačka ostaje.
     */
    fun selectLevel(floor: Int): PlaceReason? {
        val c = levelChoice ?: return null
        clearLevel()
        passageDescent = null
        if (floor != c.alt.floor) return null
        trace?.invoke("izabran nivo $floor posle prolaza (${c.steps.size} koraka) - ${c.alt.id}")
        climb = null
        landingClimb = null
        walkedX = c.walkedX
        walkedY = c.walkedY
        var reason = arriveOnLanding(c.alt) ?: run {
            moveTo(c.alt)
            PlaceReason.PROLAZ
        }
        for (s in c.steps) step(s.azimuthDeg, s.lengthM, s.redoSteps, s.timeNs)?.let { reason = it }
        return reason
    }

    /** "Ne znam" (ili nazad): pitanje za nivo se sklanja, tačka ostaje (i dalje može sama da siđe po znaku stepenica). */
    fun dismissLevel() = clearLevel()

    private fun clearLevel() {
        levelPrompt = null
        levelChoice = null
    }

    /** Dužina punog koraka za sledeći korak: podešena ([setM]; napolju se uči iz GPS-a), u zgradi najviše [INDOOR_MAX_STEP_M]. */
    fun baseStepM(setM: Float): Float =
        if (place.isCampus) setM else minOf(setM, INDOOR_MAX_STEP_BY_BUILDING[place.buildingId] ?: INDOOR_MAX_STEP_M)

    /**
     * Jedan korak u pravcu [azimuthDeg] (magnetski, sa senzora). Ako [redoSteps] > 0, toliko prethodnih
     * koraka se ponavlja u tom pravcu (ispravljen smer). [timeNs]: vreme koraka (bilo koji sat) - pauza prekida let na
     * stepeništu. Vraća razlog ako je pozicija prešla na drugo mesto.
     */
    fun step(azimuthDeg: Float, lengthM: Float, redoSteps: Int = 0, timeNs: Long? = null, stairScore: Float? = null, peak: Float? = null): PlaceReason? {
        var raw = raw ?: return null
        // Dodir na kraku: koraci pre dodira (zadržani dok je stajao - [HandlingGate]) su već u označenom mestu.
        tapFlight?.timeNs?.let { tapNs -> if (timeNs != null && timeNs < tapNs) return null }
        // Pitanje za lift čeka: korak se pamti (ponavlja se na izabranom spratu), a na ovom spratu ide dalje (možda nije
        // bio u liftu).
        if (liftPrompt != null) liftSteps += PendingStep(azimuthDeg, lengthM, redoSteps, timeNs)
        // Pitanje za nivo čeka: korak se pamti (ponavlja se na nižem nivou), dok je tačka na nivou dolaska i nije predugo.
        levelChoice?.let { c ->
            if (place != c.main.place || c.steps.size >= LEVEL_PROMPT_STEPS) clearLevel()
            else c.steps += PendingStep(azimuthDeg, lengthM, redoSteps, timeNs)
        }
        forgetCorridorBias(timeNs)
        walkedPathM += lengthM
        walkedInsideM += lengthM
        sinceEntryM += lengthM
        stepsSinceStairChange++
        lastStepM = if (climb != null || spiralWalk != null) STAIR_STEP_M else lengthM
        walkStepM = lengthM
        passage?.let { return passageStep(it, azimuthDeg, lengthM) }
        spiralWalk?.let { return spiralStep(it, azimuthDeg, lengthM, timeNs, stairScore) }
        tapFlight?.let { tap ->
            tapFlight = null
            if (climb == null && startTapClimb(tap, azimuthDeg, timeNs)) return climbStep(climb!!, azimuthDeg, redoSteps, timeNs, stairScore)
            if (match == null) match = matcherFor(place)?.start(raw.x, raw.y)
        }
        if (passageDescent != null) descendAfterPassage(azimuthDeg, lengthM, timeNs, stairScore)?.let { return it }
        climb?.let { return climbStep(it, azimuthDeg, redoSteps, timeNs, stairScore) }
        landingClimb?.let { c ->
            turnAtGate(c, azimuthDeg)?.let { return it }
            if (gateStep(c, azimuthDeg, lengthM)) return leaveThroughGateway()
        }
        val scale = graph.placement(place.buildingId).scale
        val matcher = matcherFor(place)
        var match = match
        val redo = redoSteps.coerceAtMost(stepStarts.size)
        if (redo > 0) {
            val from = stepStarts[stepStarts.size - redo]
            repeat(redo) { stepStarts.removeLast() }
            raw = from.raw
            match = from.match
            walkedX = from.walkedX
            walkedY = from.walkedY
        }
        val (dxM, dyM) = when {
            !headingFrozen -> stepVector(place, azimuthDeg, lengthM)
            place.isCampus -> frozenStepVector(gpsTrack, lengthM)
            else -> indoorFrozenStep(lengthM, timeNs) ?: stepVector(place, azimuthDeg, lengthM)
        }
        if (place.isCampus && !headingFrozen && timeNs != null && lengthM > 0f) {
            repeat(redo.coerceAtMost(courseSteps.size)) { courseSteps.removeLast() }
            repeat(redo + 1) { courseSteps.addLast(Triple(timeNs, Math.toDegrees(atan2(dxM, -dyM)), headingBiasDeg)) }
            while (timeNs - courseSteps.first().first > 2 * GPS_COURSE_NS) courseSteps.removeFirst()
        } else {
            courseSteps.clear()
            courseMismatch = null
        }
        val beforeMatch = match
        val before = match?.point
        if (place.isCampus) repeat(redo.coerceAtMost(campusTrail.size)) { campusTrail.removeLast() }
        repeat(redo + 1) {
            stepStarts.addLast(StepStart(raw, match, walkedX, walkedY))
            if (stepStarts.size > WalkingDirection.MAX_TURN_STEPS) stepStarts.removeFirst()
            raw = Offset(
                (raw.x + dxM / scale.widthM).toFloat().coerceIn(0f, 1f),
                (raw.y + dyM / scale.heightM).toFloat().coerceIn(0f, 1f),
            )
            // Tačka na vratima prolaza sa kraka ([Gateway.viaFlight]) stoji na ivici samo za rutu, koju map-matching nema - korak
            // koji ne ide u prolaz kreće od najbliže ivice koju ima.
            val known = match?.takeIf { graph.edge(it.point.from.id, it.point.to.id)?.let(graph::routeOnly) != true }
            match = matcher?.let { m -> known?.let { m.step(it, dxM, dyM) } ?: m.start(raw.x, raw.y) }
            walkedX += dxM
            walkedY += dyM
            if (place.isCampus) {
                stepsSinceGps++
                markedOutdoors = markedOutdoors?.plus(lengthM)
                varianceM2 += if (headingFrozen) FROZEN_STEP_VARIANCE_M2 else STEP_VARIANCE_M2
                campusTrail.addLast(TrailStep(meters(PdrPlace.CAMPUS, raw), azimuthDeg, lengthM, dxM, dyM))
                if (campusTrail.size > DEEP_TRAIL_STEPS) campusTrail.removeFirst()
            }
        }
        this.raw = raw
        this.match = match
        if (redo == 0 && match?.free != true) learnFromCorridor(before, match?.point, dxM, dyM, lengthM) else corridorRun = 0
        if (!place.isCampus) entryCheck?.let { check -> checkEntry(check, azimuthDeg, lengthM, redo)?.let { return it } }
        // Dok je smer zamrznut, pravac iz GPS-a je pregrub za ulazak kroz vrata po pravcu koraka (19.10.2026: duž istočnog zida
        // NTP-a lažno kroz PASAŽ) - samo ulazak u obrisu.
        if (place.isCampus && headingFrozen) campusSteps.clear()
        else if (place.isCampus && lengthM > 0f) {
            campusSteps.addLast(PointM(dxM / lengthM, dyM / lengthM))
            if (campusSteps.size > ENTER_STEPS) campusSteps.removeFirst()
        }
        if (place.isCampus) {
            clearSpiral()
            recentScores.clear()
            recentStepNs.clear()
            recentPlanHeadings.clear()
        }
        if (!place.isCampus) {
            recentScores.addLast(stairScore)
            if (recentScores.size > GAIT_STEPS) recentScores.removeFirst()
            recentPlanHeadings.addLast(headingOnPlan(azimuthDeg))
            if (recentPlanHeadings.size > OUTER_DOOR_STEPS) recentPlanHeadings.removeFirst()
            if (timeNs != null && redo == 0) {
                val previousNs = recentStepNs.lastOrNull()
                stepsAfterPause = when {
                    previousNs == null -> Int.MAX_VALUE / 2
                    timeNs - previousNs >= SPIRAL_REENTER_PAUSE_NS -> 0
                    else -> (stepsAfterPause + 1).coerceAtMost(Int.MAX_VALUE / 2)
                }
                recentStepNs.addLast(timeNs)
                if (recentStepNs.size > 3) recentStepNs.removeFirst()
                if (peak != null) {
                    recentPeaks.addLast(timeNs to peak)
                    if (recentPeaks.size > FLIGHT_ENTER_STEPS) recentPeaks.removeFirst()
                }
            }
            val at = match?.let { local(it.shownX, it.shownY) } ?: local(raw.x, raw.y)
            watch.step(azimuthDeg, redo, timeNs, at)
            watch.trim(WATCH_STEPS)
            trackSpiral(azimuthDeg, redo, timeNs, at, stairScore)
            if (returnToSpiral(azimuthDeg) || startSpiral(azimuthDeg, from = beforeMatch) || startSpiral(azimuthDeg)) return null
            if (startClimb(azimuthDeg)) return null
            stairTurnNearby(azimuthDeg)?.let { return it }
            val carry = spiralCarry
            if (carry != null) carrySpiral(carry, azimuthDeg, lengthM, timeNs)?.let { return it }
            else spiralNearby(azimuthDeg)?.let { return it }
        }
        if (++stepsSinceChange < MIN_STEPS_BETWEEN_CHANGES) return null
        return if (place.isCampus) enterBuilding(lengthM.toDouble() * (redo + 1)) else leaveThroughGateway() ?: leaveThroughOuterDoor()
    }

    /**
     * GPS lokacija. Napolju povlači poziciju ka sebi (jače što je tačnija, a PDR nesigurniji); bez praćenja
     * ([tracking]) pozicija je GPS lokacija. U zgradi samo potvrđuje izlazak. Vraća razlog ako je pozicija preskočila.
     */
    fun onGps(fix: GpsFix, tracking: Boolean): PlaceReason? {
        val raw = raw ?: return null
        if (passage != null) return null
        // Lokacija van mape kampusa se ne koristi: tamo tačka ne može da se prikaže, a kod kuće (proba džepa na planu
        // NTP-a, 11.10.2026) je GPS izlazak izbacivao tačku iz zgrade čim stigne prva tačna lokacija.
        if (fix.point.x !in 0.0..campus.widthM.toDouble() || fix.point.y !in 0.0..campus.heightM.toDouble()) return null
        if (!place.isCampus) {
            if (headingFrozen) trackIndoorGps(fix)
            entryCheck?.let { if (fix.accuracyM <= GPS_DOOR_ACCURACY_M) it.gps = fix }
            val detector = exitDetector ?: return null
            detector.onFix(fix)
            if (!detector.isKnown || detector.current != null) return null
            // GPS tik uz zgradu još nije izlazak: posle ulaska GPS par sekundi zaostaje ispred vrata (teren 05.10.2026, NTP:
            // ulaz -> GPS izlaz -> ulaz ... 5 puta za 20 s, "uđe ali nestane"). Kroz vrata izlazi PDR; GPS je rezerva.
            if ((campus.building(place.buildingId)?.distanceToWallM(fix.point) ?: Double.POSITIVE_INFINITY) < maxOf(GPS_EXIT_WALL_M, fix.accuracyM.toDouble())) return null
            // Detektor pamti potvrđeno "napolju" i od ranije (posle toga svaka lokacija prolazi gornji uslov) - izlazak samo uz
            // dovoljno tačnu lokaciju. Teren 10.10.2026, NTP: korisnik u holu, a prva lokacija posle Start-a (poslednja poznata,
            // tačnost 25 m) ga je izbacila napolje 1 s posle Start-a.
            // Teren 12.10.2026, NTP: korisnik na stepeništu II -> I (uz staklenu fasadu), lokacija tačnosti 19 m daleko od
            // zgrade - izlazak (i 12 s kasnije sa 11,6 m). Pravi GPS izlasci na snimcima (03.-12.10.) su imali tačnost 3-8,6 m.
            if (fix.accuracyM > min(BuildingDetector.MAX_OUTSIDE_ACCURACY_M, GPS_EXIT_MAX_ACCURACY_M)) return null
            // Napolje se izlazi samo sa sprata koji ima ulaz sa kampusa. Teren 19.10.2026 uveče, NTP S1 P -> III (uz staklenu
            // fasadu): GPS je za 30 s odlutao 25 m na zapad, sa tačnošću 9 m i bolje - izlazak sa II sprata, penjanje izgubljeno.
            if (gateways[place].orEmpty().none { it.target.type == NodeType.ULAZ && !it.target.isIndoor }) return null
            // Ni sa stepeništa (teren 21.10.2026, Kula: GPS tačnosti 3,5 m 15 m van zgrade dok je korisnik na spirali), ni
            // odmah posle ulaska ([GPS_EXIT_MIN_WALK_M]).
            if (onStairs || walkedInsideM < GPS_EXIT_MIN_WALK_M) return null
            exitByGps(fix)
            return PlaceReason.GPS_IZLAZ
        }
        if (fix.accuracyM > MAX_FUSE_ACCURACY_M) return null
        markedOutdoors?.let { walkedM ->
            val p = meters(PdrPlace.CAMPUS, raw)
            val off = distance(p, fix.point)
            if (tracking) {
                if (off > maxOf(MARK_AGREE_M, fix.accuracyM.toDouble()) && walkedM < MARK_TRUST_M) return null
            } else {
                val first = markedFix ?: fix.also { markedFix = it }
                val noise = maxOf(MARK_GPS_MOVED_M, first.accuracyM.toDouble(), fix.accuracyM.toDouble())
                if (distance(first.point, fix.point) <= noise) return null
            }
            trace?.invoke(String.format(Locale.ROOT, "GPS posle \"Ovde sam\": %.1f m od tačke (tačnost %.0f m), pređeno %.0f m - koristi se", off,
                fix.accuracyM, walkedM))
            markedOutdoors = null
        }
        lastFusedFix = fix
        if (fix.accuracyM <= GPS_COURSE_MAX_ACCURACY_M) {
            gpsTrack.addLast(fix)
            while (gpsTrack.size > 1 && (gpsTrack.size > GPS_TRACK_MAX ||
                    fix.elapsedNs - gpsTrack.first().elapsedNs > GPS_COURSE_NS)) gpsTrack.removeFirst()
        }
        val gpsVariance = (fix.accuracyM * fix.accuracyM).toDouble()
        if (!tracking) {
            setAnchor(PdrPlace.CAMPUS, relative(PdrPlace.CAMPUS, fix.point))
            varianceM2 = gpsVariance
            return null
        }
        gpsThroughDoor(fix)?.let { return enter(it) }
        // Dok korisnik stoji, nova lokacija ne donosi novo znanje (greška GPS-a se sporo menja), a Kalman bi je brojao kao
        // nezavisno merenje i za par desetina sekundi preneo tačku na GPS. Teren 19.10.2026 uveče, ispred AMF-a: "Ovde sam"
        // 10 koraka ispred vrata, 15 s stajanja, GPS (tačnost 3,5 m) je tačku povukao 6 m ka vratima i ulazak je okinuo
        // ~3 koraka prerano (17.10. isto, "skoro 10 koraka"). Stojeći povlači samo lokacija tačnija od same tačke (skok GPS-a
        // se broji i dok stoji).
        val p = meters(PdrPlace.CAMPUS, raw)
        val dx = fix.point.x - p.x
        val dy = fix.point.y - p.y
        if (hypot(dx, dy) > GATE_SIGMAS * sqrt(varianceM2 + gpsVariance)) {
            if (++gpsOutliers < MAX_GPS_OUTLIERS) return null
            setAnchor(PdrPlace.CAMPUS, relative(PdrPlace.CAMPUS, fix.point))
            varianceM2 = gpsVariance
            return PlaceReason.GPS_SKOK
        }
        gpsOutliers = 0
        if (stepsSinceGps == 0 && gpsVariance >= varianceM2) return null
        stepsSinceGps = 0
        val k = varianceM2 / (varianceM2 + gpsVariance)
        this.raw = relative(PdrPlace.CAMPUS, PointM(p.x + k * dx, p.y + k * dy))
        varianceM2 *= 1 - k
        return null
    }


    /**
     * Napolju (posle GPS lokacije): za koliko stepeni okrenuti smer koraka da ide pravcem GPS-a, kad se dosledno razilaze
     * (vidi [COURSE_FIX_DEG]); null ako je u redu ili se ne zna. Posle ispravke se meri iznova (samo novi koraci).
     */
    fun courseError(poseSinceNs: Long): Double? {
        val error = courseMismatchNow(poseSinceNs)
        if (error == null) {
            courseMismatch = null
            return null
        }
        val now = gpsTrack.last().elapsedNs
        val since = courseMismatch
        if (since == null || abs(angleDeg(error - since.second)) > COURSE_AGREE_DEG) {
            courseMismatch = now to error
            return null
        }
        if (now - since.first < COURSE_HOLD_NS) return null
        courseMismatch = null
        courseSteps.clear()
        val mean = since.second + angleDeg(error - since.second) / 2
        trace?.invoke(String.format(Locale.ROOT, "smer koraka %+.0f° pored pravca GPS-a - ispravljeno", -mean))
        return mean
    }

    /** Razlika pravca GPS-a i koraka na poslednjem prozoru, samo od [poseSinceNs] (telefon tada u istom položaju). */
    private fun courseMismatchNow(poseSinceNs: Long): Double? {
        val (gpsDeg, steps) = courseWindow(poseSinceNs) ?: return null
        val stepsDeg = meanDeg(steps.map { it.second }) ?: return null
        val error = angleDeg(gpsDeg - stepsDeg)
        return error.takeIf { abs(it) > COURSE_FIX_DEG }
    }

    /**
     * Prava deonica napolju na poslednjem prozoru GPS-a, samo od [poseSinceNs]: pravac GPS-a (geografski) i koraci u njoj
     * ([courseSteps], bar [COURSE_MIN_STEPS] istog pravca); inače null.
     */
    private fun courseWindow(poseSinceNs: Long): Pair<Double, List<Triple<Long, Double, Float>>>? {
        if (!place.isCampus || headingFrozen || gpsTrack.size < 3) return null
        if (gpsTrack.any { it.accuracyM > COURSE_MAX_ACCURACY_M }) return null
        val first = gpsTrack.first()
        val last = gpsTrack.last()
        if (first.elapsedNs < poseSinceNs || last.elapsedNs - first.elapsedNs < GPS_COURSE_NS * 3 / 4) return null
        val dx = last.point.x - first.point.x
        val dy = last.point.y - first.point.y
        val d = hypot(dx, dy)
        val path = gpsTrack.zipWithNext { a, b -> hypot(b.point.x - a.point.x, b.point.y - a.point.y) }.sum()
        if (d < COURSE_CHECK_MIN_M || d < COURSE_GPS_STRAIGHT * path) return null
        val steps = courseSteps.filter { it.first in first.elapsedNs..last.elapsedNs }
        if (steps.size < COURSE_MIN_STEPS) return null
        return Math.toDegrees(atan2(dx, -dy)) to steps
    }

    /** Srednji pravac (stepeni) ako su pravci dosledni ([COURSE_STEP_CONSISTENCY]), inače null. */
    private fun meanDeg(headings: List<Double>): Double? {
        val sx = headings.sumOf { sin(Math.toRadians(it)) }
        val sy = headings.sumOf { cos(Math.toRadians(it)) }
        if (hypot(sx, sy) < COURSE_STEP_CONSISTENCY * headings.size) return null
        return Math.toDegrees(atan2(sx, sy))
    }

    /**
     * Napolju (posle GPS lokacije): na pravoj deonici koja počinje posle prethodne naučene greška smera bez ispravke (smer
     * koraka minus ispravka naspram pravca GPS-a) ulazi u ispravku napolju ([outdoorErrorDeg], vidi [OUTDOOR_BIAS_SAMPLES]).
     * Veća od [OUTDOOR_MAX_ERROR_DEG] je odstupanje telefona (džep, [courseError]), ne kompas.
     */
    fun learnOutdoorBias(poseSinceNs: Long) {
        val now = gpsTrack.lastOrNull()?.elapsedNs ?: return
        outdoorLearnedNs?.let { if (now - it > OUTDOOR_FORGET_NS || now < it) { outdoorErrors.clear(); outdoorLearnedNs = null } }
        val (gpsDeg, steps) = courseWindow(maxOf(poseSinceNs, (outdoorLearnedNs ?: Long.MIN_VALUE) + 1)) ?: return
        val raw = meanDeg(steps.map { it.second - it.third }) ?: return
        val error = angleDeg(raw - gpsDeg)
        if (abs(error) > OUTDOOR_MAX_ERROR_DEG) return
        outdoorErrors.addLast(error.toFloat())
        while (outdoorErrors.size > OUTDOOR_BIAS_SAMPLES) outdoorErrors.removeFirst()
        outdoorLearnedNs = now
        trace?.invoke(String.format(Locale.ROOT, "greška smera napolju %+.0f° (ispravka napolju %s)", error,
            outdoorErrorDeg?.let { String.format(Locale.ROOT, "%+.0f°", -it) } ?: "još ne"))
    }

    private fun angleDeg(a: Double): Double = ((a % 360.0) + 540.0) % 360.0 - 180.0

    /**
     * Korak napolju dok je smer zamrznut: pravcem kojim se GPS pomerio ([GPS_COURSE_NS], bar [GPS_COURSE_MIN_M]); bez toga
     * korak ne pomera tačku (vodi je samo GPS). Mapa kampusa je u metrima, sever gore.
     */
    private fun frozenStepVector(track: ArrayDeque<GpsFix>, lengthM: Float): Pair<Double, Double> {
        val first = track.firstOrNull() ?: return 0.0 to 0.0
        val last = track.last()
        val dx = last.point.x - first.point.x
        val dy = last.point.y - first.point.y
        val d = hypot(dx, dy)
        if (d < GPS_COURSE_MIN_M) return 0.0 to 0.0
        return lengthM * dx / d to lengthM * dy / d
    }

    /**
     * GPS lokacija u zgradi dok je smer zamrznut: pamti se samo tačna ([INDOOR_GPS_MAX_ACCURACY_M]), na spratu sa ulazom sa
     * kampusa, do [INDOOR_GPS_ENTRY_M] od ulaska spolja.
     */
    private fun trackIndoorGps(fix: GpsFix) {
        if (fix.accuracyM > INDOOR_GPS_MAX_ACCURACY_M || sinceEntryM > INDOOR_GPS_ENTRY_M) return
        if (gateways[place].orEmpty().none { it.target.type == NodeType.ULAZ && !it.target.isIndoor }) return
        indoorGpsTrack.addLast(fix)
        while (indoorGpsTrack.size > 1 && (indoorGpsTrack.size > GPS_TRACK_MAX ||
                fix.elapsedNs - indoorGpsTrack.first().elapsedNs > GPS_COURSE_NS)) indoorGpsTrack.removeFirst()
    }

    /**
     * Korak u zgradi dok je smer zamrznut: pravcem kojim se GPS pomerio ([frozenStepVector], [trackIndoorGps]) u metrima plana;
     * null ako pravca nema (ili su lokacije starije od [GPS_COURSE_NS]) - tada zamrznutim smerom, kao ranije. Teren 28.10.2026,
     * NTP: ~5 min u džepu sa ugašenim ekranom, ulazak na glavni ulaz FTN-a (dobro), pa ~25 m kroz hol ka zapadu - koraci
     * zamrznutim smerom su tačku vodili ka jugoistoku, "Ovde sam" 21,9 m; GPS (tačnost 5-9 m, staklena fasada) je pratio hod.
     */
    private fun indoorFrozenStep(lengthM: Float, timeNs: Long?): Pair<Double, Double>? {
        val last = indoorGpsTrack.lastOrNull() ?: return null
        if (indoorGpsTrack.size < 2 || sinceEntryM > INDOOR_GPS_ENTRY_M || timeNs == null || timeNs - last.elapsedNs > GPS_COURSE_NS) return null
        val (ex, ey) = frozenStepVector(indoorGpsTrack, 1f)
        if (ex == 0.0 && ey == 0.0) return null
        // Mapa kampusa: x istok, y jug; "gore" plana je azimut rotacije smeštaja.
        val rad = Math.toRadians(Math.toDegrees(atan2(ex, -ey)) - graph.placement(place.buildingId).rotationDeg)
        return lengthM * sin(rad) to -lengthM * cos(rad)
    }

    /**
     * Korak u metrima plana mesta [plan] (x udesno, y naniže); smer je ispravljen zakrenutošću zgrade u kojoj
     * je korisnik ([place]) - u prolazu se korak meri na mapi kampusa.
     */
    private fun stepVector(plan: PdrPlace, azimuthDeg: Float, lengthM: Float): Pair<Double, Double> {
        val rad = Math.toRadians((azimuthDeg + headingBiasDeg - planUp.getValue(plan.buildingId)).toDouble())
        return lengthM * sin(rad) to -lengthM * cos(rad)
    }

    private fun setAnchor(place: PdrPlace, point: Offset) {
        anchorDistorted = false
        if (this.place.isCampus && !place.isCampus) {
            walkedInsideM = 0.0
            sinceEntryM = 0.0
        }
        this.place = place
        syncCorridorGroup()
        if (!place.isCampus) {
            gpsTrack.clear()
            doorFixes.clear()
            lastFusedFix = null
        }
        indoorGpsTrack.clear()
        stepsSinceGps = 0
        raw = point
        match = matcherFor(place)?.start(point.x, point.y)
        passage = null
        passageDescent = null
        climb = null
        tapFlight = null
        spiralWalk = null
        spiralReturn = null
        spiralCarry = null
        landingClimb = null
        offFlightStair = null
        watch = StairWalk()
        corridorRun = 0
        anchorPlace = place
        anchor = meters(place, point, local = true)
        walkedX = 0.0
        walkedY = 0.0
        walkedPathM = 0.0
        pathInterrupted = false
        stepStarts.clear()
        gpsOutliers = 0
        markedOutdoors = null
        markedFix = null
        exitDetector = if (place.isCampus) null else BuildingDetector(campus)
        stepsSinceChange = MIN_STEPS_BETWEEN_CHANGES
        pendingEntry = null
        entryCheck = null
        campusSteps.clear()
        campusTrail.clear()
    }

    /** Prelaz: pozicija na čvoru [node] (zgrada ili kampus). */
    private fun moveTo(node: Node) {
        setAnchor(node.place, Offset(node.x, node.y))
        varianceM2 = KNOWN_VARIANCE_M2
        stepsSinceChange = 0
    }

    /**
     * Greška smera: ugao od stvarnog puta (od sidra do [point]) do PDR puta (zbir koraka od sidra, sa ispravkom
     * koja je tada važila - [headingBiasDeg]). Samo na istom spratu kao sidro.
     */
    private fun checkHeading(place: PdrPlace, point: Offset): HeadingCheck? {
        val anchor = anchor ?: return null
        if (place != anchorPlace || passage != null) return null
        if (pathInterrupted) return HeadingCheck.Interrupted
        val actual = meters(place, point, local = true)
        val ax = actual.x - anchor.x
        val ay = actual.y - anchor.y
        val actualM = hypot(ax, ay)
        val walkedM = hypot(walkedX, walkedY)
        if (actualM < MIN_BIAS_DISTANCE_M || walkedM < MIN_BIAS_DISTANCE_M) {
            return HeadingCheck.TooShort(walkedM.toFloat(), actualM.toFloat())
        }
        val residual = angleDiffDeg(azimuthOf(walkedX, walkedY), azimuthOf(ax, ay))
        return HeadingCheck.Measured(
            errorDeg = angleDiffDeg(residual - headingBiasDeg, 0f),
            residualDeg = residual,
            walkedM = walkedM.toFloat(),
            actualM = actualM.toFloat(),
            reliable = actualM / walkedM in BIAS_LENGTH_RATIO && abs(residual) <= MAX_BIAS_CORRECTION_DEG &&
                walkedM >= MIN_BIAS_STRAIGHTNESS * walkedPathM && !anchorDistorted,
            applied = applyCorrection,
        )
    }

    /**
     * Korak tačke od [from] do [to] na grafu sprata (korak [dxM]/[dyM], sa ispravkom smera): ako tačka već [CORRIDOR_RUN_STEPS]
     * koraka napreduje duž hodnika istog pravca, razlika smera koraka od pravca hodnika pomera [corridorBiasDeg].
     */
    private fun learnFromCorridor(from: EdgePoint?, to: EdgePoint?, dxM: Double, dyM: Double, lengthM: Float) {
        // Za vreme provere posle ulaska ispravka se ne primenjuje ([corridorBiasDeg]) - razlika tada nije merena uz nju.
        if (from == null || to == null || place.isCampus || entryCheck != null || headingFrozen || lengthM < CORRIDOR_MIN_STEP_M ||
            to.from.type in ROOM_NODE_TYPES || to.to.type in ROOM_NODE_TYPES
        ) {
            corridorRun = 0
            return
        }
        val a = local(to.from.x, to.from.y)
        val b = local(to.to.x, to.to.y)
        if (distance(a, b) < CORRIDOR_MIN_EDGE_M) {
            corridorRun = 0
            return
        }
        // Pravac ivice bez smera (0..180) i razlika koraka od njega (−90..90).
        val axis = normalizeDeg(azimuthOf(b.x - a.x, b.y - a.y)) % 180f
        val diff = angleDiffDeg(azimuthOf(dxM, dyM), axis).let { if (abs(it) > 90f) angleDiffDeg(it, 180f) else it }
        val progress = distance(local(from.x, from.y), local(to.x, to.y))
        val sameAxis = corridorAxisDeg?.let { abs(angleDiffDeg(it, axis)).let { d -> minOf(d, 180f - d) } <= CORRIDOR_LEARN_DEG / 2 } ?: false
        if (abs(diff) > CORRIDOR_LEARN_DEG || progress < 0.5 * lengthM) {
            corridorRun = 0
            corridorAxisDeg = null
            return
        }
        corridorRun = if (sameAxis) corridorRun + 1 else 1
        corridorAxisDeg = axis
        if (corridorRun < CORRIDOR_RUN_STEPS || !applyCorrection) return
        learnedCorridorBias = (learnedCorridorBias - CORRIDOR_GAIN * diff).coerceIn(-CORRIDOR_MAX_DEG, CORRIDOR_MAX_DEG)
        corridorLearnedNs = lastStepNs
    }

    // Vreme tekućeg koraka (za [corridorLearnedNs]).
    private var lastStepNs: Long? = null

    /** Posle [CORRIDOR_FORGET_NS] bez učenja ispravka iz hodnika se briše (počinje se iz zajedničke). */
    private fun forgetCorridorBias(timeNs: Long?) {
        lastStepNs = timeNs
        syncCorridorGroup()
        val learned = corridorLearnedNs ?: return
        // Starije vreme (koraci ponovljeni posle pitanja za lift) ne briše.
        if (timeNs != null && timeNs - learned > CORRIDOR_FORGET_NS) {
            learnedCorridorBias = 0f
            corridorLearnedNs = null
        }
    }

    /** Sidro i PDR put od njega (metri plana mesta sidra, bez smeštaja) - za analizu promašaja u replay-u. */
    internal class AnchorTrace(val place: PdrPlace, val anchor: PointM, val walkedX: Double, val walkedY: Double, val interrupted: Boolean)

    internal val anchorTrace: AnchorTrace?
        get() = anchor?.let { AnchorTrace(anchorPlace ?: return null, it, walkedX, walkedY, pathInterrupted) }

    /** Odluke o ulasku i prelazima, tekstom - za analizu u replay-u. */
    internal var trace: ((String) -> Unit)? = null

    /** Metri plana mesta [place] (bez smeštaja) - za analizu promašaja u replay-u. */
    internal fun localMeters(place: PdrPlace, p: Offset): PointM = meters(place, p, local = true)

    /** Metri plana mesta (bez smeštaja) čvora/tačke. */
    private fun local(x: Float, y: Float): PointM = meters(place, Offset(x, y), local = true)

    /**
     * Tačka na grafu stigla do stepeništa (ivica do čvora stepeništa, blizu njega) -> hod po stepeništu. Koraci pre toga
     * ([watch]) ostaju u hodu - prvi let je možda već počeo.
     */
    private fun startClimb(azimuthDeg: Float): Boolean {
        // Tek sišao sa stepeništa (kod dna kraka) - ne ulazi odmah opet.
        if (++stepsSinceStairExit < STAIR_REENTER_STEPS) return false
        val point = (match ?: return false).point
        offFlightStair?.let { (key, floor) ->
            val here = local(point.x, point.y)
            val away = floor != place.floor ||
                stairs[key]?.nodesOn(place.floor)?.all { distance(local(it.x, it.y), here) > OFF_FLIGHT_CLEAR_M } != false
            if (away) offFlightStair = null
        }
        if (descendAfterBounce(azimuthDeg) || flightAlongsideCorridor(point, azimuthDeg) || flightByGait(point, azimuthDeg)) return true
        sideDownFlight(point, azimuthDeg)?.let { (stair, variant, progress) ->
            // Let se broji od vrha kraka: hodnik AMF prizemlja ide istim pravcem kao bočni krak, pa bi "prvi let" sa hodom kroz
            // hodnik bio duži od [MAX_FLIGHT_STEPS] i okret na podestu se ne bi računao (teren 16.10.2026, a-m1: posle srednjeg
            // kraka "vratio se" u prizemlje).
            watch = StairWalk()
            beginClimb(stair, up = false, progress, onFlight = true, azimuthDeg, variant)
            // Smer kraka sa crteža, ne iz ovog koraka - na krak se stiže iz okreta (127-137° naspram kraka 180°), pa bi
            // sledeći korak niz krak bio "početak okreta na podestu".
            // Tačka je već na vrhu kraka (do trake nema podesta sprata), pa silazak ne čeka znak stepenica ([holdsDescent]):
            // na krakovima AMF S1 znak ostaje nizak (0-0,5), pa je tačka 20.10.2026 uveče čekala na vrhu 11 koraka ("kasnili
            // koraci na stepenicama").
            climb?.let {
                it.flightHeading = normalizeDeg(flightPlanDeg(it) - headingBiasDeg + planUp.getValue(place.buildingId))
                it.descentStarted = true
            }
            return true
        }
        val node = listOf(point.from, point.to).firstOrNull { it.type == NodeType.STEPENISTE } ?: return false
        val stair = stairs[stairKey(node)] ?: return false
        if (offFlightStair?.first == stair.key) return false
        // Spirala (Kula) se ne prati kao hod po stepeništu - sprat menja pun krug ([spiralNearby]).
        if (stair.key in SPIRAL_STAIRS) return false
        val corridor = stair.corridor(node)
        val other = if (point.from.id == node.id) point.to else point.from
        val s = local(node.x, node.y)
        val here = local(point.x, point.y)
        // Krak naviše do podesta je i HOD ivica sa stepenicima (AMF S1 sa -1: srednji krak do podesta trema ka Kuli; NB S:
        // krak do podesta prolaza ka Amfiteatrima). Ivica hodnik - stepenište je tu kratka (AMF: 0,8 m), pa je tačka preskoči
        // i ide krakom kao hodnikom - punim koracima, pravo u trem ka Kuli (teren 10.10.2026: "prelaz iz -1 na P kod
        // amfiteatara"). Tačka na kraku, korakom od dna ka podestu -> penje se krakom.
        val onFlight = other.id != corridor.id && !node.id.endsWith(DOWN_FOOT_SUFFIX) && graph.edge(node.id, other.id)?.steps == true &&
            pathsOf(stair, place.floor) != null
        var progress = 0.0
        if (onFlight) {
            val o = local(other.x, other.y)
            if (abs(angleDiffDeg(headingOnPlan(azimuthDeg), azimuthOf(o.x - s.x, o.y - s.y))) >= 90f) return false
            if (onlyWeakSteps()) {
                // Bez hoda se ne ide ni krakom kao hodnikom: tačka ostaje gde je bila pre ovog koraka.
                stepStarts.lastOrNull()?.let { start ->
                    raw = start.raw
                    match = start.match
                    walkedX = start.walkedX
                    walkedY = start.walkedY
                }
                return false
            }
            progress = (distance(here, s) / distance(o, s)).coerceIn(0.0, 1.0)
        } else {
            // Isto dno kraka, još na kratkoj ivici iz hodnika.
            if (graph.neighbors(node.id).any { (n, _) -> n.floor == node.floor && graph.edge(node.id, n.id)?.steps == true } && onlyWeakSteps()) return false
            // Samo iz hodnika; preko međupodesta (iz prolaza NB - AMF ka holu) se silazi na sprat, ne ulazi u krak. Hodnik može
            // biti i sa druge strane čvora stepeništa (NTP S1-D od 16.10.2026: i iz hodnika kod lifta L1), ali ne traka ka
            // bočnom kraku (AMF S1 - tu silazak prepoznaje [sideDownFlight]).
            val from = other.takeIf { it.id == corridor.id || (it.type == NodeType.HODNIK && downChain(node, it) == null) } ?: return false
            // Dno krakova naniže koje je račvanje ka bočnim krakovima (AMF S1 od 16.10.2026, ~7 m pre krakova): silazak počinje
            // tek na vrhu kraka ([sideDownFlight]).
            if (corridorsAround(node, corridor.id).any { downChain(node, it) != null }) return false
            val c = local(from.x, from.y)
            val edge = distance(s, c)
            if (distance(here, s) > min(STAIR_ENTER_M, edge / 2)) return false
            if (!walkingCadence()) return false
            // Samo korakom ka stepeništu - tačka koja se od njega udaljava (tek označena pored stepeništa, pa hod ka hodniku)
            // nije na kraku (teren 09.10.2026 uveče, NTP III: posle 2 koraka od S1 tačka je opet ušla na krak).
            // Ili pravcem kraka: sa podesta sprata između dva kraka (silazak preko više spratova, NTP 10.10.2026) se na krak
            // naniže stiže sa strane, ne iz hodnika.
            val heading = headingOnPlan(azimuthDeg)
            val towardStair = abs(angleDiffDeg(heading, azimuthOf(s.x - c.x, s.y - c.y)))
            val alongFlight = pathsOf(stair, place.floor)?.minOfOrNull { p ->
                val (a, b) = if (node.id.endsWith(DOWN_FOOT_SUFFIX)) p[3] to p[2] else p[0] to p[1]
                val pa = local(a.x, a.y)
                val pb = local(b.x, b.y)
                abs(angleDiffDeg(heading, azimuthOf(pb.x - pa.x, pb.y - pa.y)))
            } ?: towardStair
            val gaitDown = node.id.endsWith(DOWN_FOOT_SUFFIX) && gaitDescends(recentScores) && alongFlight <= STAIR_ENTER_GAIT_DEG
            if (min(towardStair, alongFlight) > STAIR_ENTER_DEG && !gaitDown) return false
            // Krak naniže koji vodi od odredišta ([descentAwayFromDestination]): samo uz znak silaska iz ubrzanja i pravcem ka
            // stepeništu ili kraku (bez šireg praga za kompas). Teren 17.11.2026 (NB P, odredište Čitaonica kroz Kulu): posle ulaska
            // tačka je dvaput otišla niz krak ka suterenu - prvo pravcem 35° (ulazak 4-8 m pre korisnika, znak 0,1-0,3), pa posle
            // "Ovde sam" pri skretanju ka Kuli (korak 295°, krak 0°, znak 0,4-0,8 u holu); "Ovde sam" 9 i 12 m. Isto 13.11. i 16.11.
            // (odredište 208, II sprat).
            if (node.id.endsWith(DOWN_FOOT_SUFFIX) && descentAwayFromDestination(stair) &&
                (!gaitDescends(recentScores) || min(towardStair, alongFlight) > STAIR_ENTER_DEG)
            ) return false
        }
        // Sa dna kraka naniže se (verovatno) silazi; putanju potvrđuje ili menja strana okreta na međupodestu.
        beginClimb(stair, up = !node.id.endsWith(DOWN_FOOT_SUFFIX), progress, onFlight, azimuthDeg)
        return true
    }

    /**
     * Silazak je malo pre toga vraćen u hodnik ([backToCorridor], do [BOUNCE_DESCENT_STEPS] koraka), a sada koraci po ubrzanju
     * liče na stepenice ([gaitDescends]) i idu pravcem kraka naniže sa ovog sprata (do [STAIR_ENTER_GAIT_DEG]): ipak silazi - sa dna
     * kraka naniže. Na isto stepenište se inače ne ulazi dok se tačka ne udalji [OFF_FLIGHT_CLEAR_M]. Teren 03.11.2026 popodne (NTP III,
     * S1, izlazak iz zgrade): na vrhu kraka par sitnih koraka i okret (31°, 18° naspram kraka ~90°) - "koraci van kraka", ponovljeni
     * koraci su tačku odneli 3,7 m do dna kraka naviše; 13 koraka silaska (znak 0,4-1,2) nije prepoznato i korisnik je na II sprat
     * tačku postavio ručno. Krak naviše sa istog sprata ide istim pravcem (S1 NTP-a), pa samo posle vraćenog SILASKA.
     */
    private fun descendAfterBounce(azimuthDeg: Float): Boolean {
        val bounce = descentBounce ?: return false
        if (bounce.floor != place.floor || offFlightStair != (bounce.stairKey to bounce.floor) || ++bounce.steps > BOUNCE_DESCENT_STEPS) {
            descentBounce = null
            return false
        }
        val stair = stairs[bounce.stairKey] ?: return false
        val paths = pathsOf(stair, place.floor) ?: return false
        if (stair.downNodes[place.floor] == null || !gaitDescends(recentScores) || !walkingCadence()) return false
        val heading = headingOnPlan(azimuthDeg)
        val along = paths.minOf { p ->
            val a = local(p[3].x, p[3].y)
            val b = local(p[2].x, p[2].y)
            abs(angleDiffDeg(heading, azimuthOf(b.x - a.x, b.y - a.y)))
        }
        if (along > STAIR_ENTER_GAIT_DEG) return false
        trace?.invoke("stepenište ${stair.key}: posle povratka u hodnik koraci liče na silazak - ipak silazi")
        descentBounce = null
        offFlightStair = null
        beginClimb(stair, up = false, 0.0, onFlight = false, azimuthDeg)
        return true
    }

    /**
     * Među poslednjih [FLIGHT_ENTER_STEPS] koraka u poslednjih [FLIGHT_ENTER_NS] nema nijednog pune dužine: premeštanje telefona u mestu,
     * ne hod. Bez podatka o vrhu - ne. Teren 07.11.2026 (AMF -1, stajao kod vrata Biblioteke 2 m od dna srednjeg kraka S1, posle "Ovde
     * sam" isto): 5 i 6 sitnih koraka (vrh 0,7-1,1, ukupno ~2 m) odnelo je tačku na krak - "tačka je prešla na stepenice već dok sam
     * stajao". Na svim snimcima 78 ulazaka na krak koji je HOD ivica (AMF S1 sa -1, NB S iz prizemlja): skoro svi imaju bar jedan pun
     * korak među poslednja četiri, bez njega su ova dva i stajanje 22.10. Samo za te krakove: na drugim stepeništima pravi ulasci često
     * imaju samo slabe korake pre kraka (23 od 187 ulazaka sa promenom sprata).
     */
    private fun onlyWeakSteps(): Boolean {
        val (lastNs, _) = recentPeaks.lastOrNull() ?: return false
        return recentPeaks.none { (t, peak) -> lastNs - t <= FLIGHT_ENTER_NS && AccelStepDetector.isFullStep(peak) }
    }

    /** Bar jedan od poslednja dva razmaka koraka je korak hoda ([STAIR_ENTER_MAX_GAP_NS]); bez vremena (ili manje koraka) - da. */
    private fun walkingCadence(): Boolean =
        recentStepNs.size < 3 || (1 until recentStepNs.size).any { recentStepNs[it] - recentStepNs[it - 1] in STAIR_ENTER_MIN_GAP_NS..STAIR_ENTER_MAX_GAP_NS }

    /**
     * Silazak stepeništem [stair] sa ovog sprata vodi od odredišta: odredište je u istoj zgradi na ovom ili višem spratu, ili u
     * drugoj zgradi, a nijedan niži sprat stepeništa nema izlaz ni prolaz ([gateways]; NB P -> suteren). Bez odredišta - ne.
     * Replay 29.10.2026 (NB III -> NTP-307): sa III se silazi preko II (bez izlaza) do P - niži spratovi se gledaju svi.
     */
    private fun descentAwayFromDestination(stair: Stair): Boolean {
        val dest = destination ?: return false
        if (dest.buildingId == stair.buildingId) return dest.floor >= place.floor
        return (stair.nodes.keys + stair.downNodes.keys).filter { it < place.floor }
            .all { gateways[PdrPlace(stair.buildingId, it)].isNullOrEmpty() }
    }

    private fun beginClimb(stair: Stair, up: Boolean, progress: Double, onFlight: Boolean, azimuthDeg: Float, variant: Int = 0) {
        trace?.invoke(String.format(Locale.ROOT, "stepenište %s: ulaz (%s, varijanta %d, krak %.2f%s)", stair.key, if (up) "gore" else "dole",
            variant, progress, if (onFlight) ", na kraku" else ""))
        val entryRaw = raw
        val entryMatch = match
        climb = Climb(stair, watch).apply {
            this.up = up
            this.variant = variant
            lastHeading = azimuthDeg
            this.progress = progress
            if (onFlight) flightHeading = azimuthDeg
            this.entryRaw = entryRaw
            this.entryMatch = entryMatch
            entryWalked = walkedX to walkedY
            // Znak koraka do stepeništa ide uz silazak ([holdsDescent], [offFlight]).
            if (!up) scores.addAll(recentScores)
        }.also(::showClimb)
        recentScores.clear()
        climb?.walk?.markStairStart()
        watch = StairWalk()
        stepStarts.clear()
    }

    /**
     * Krak naviše koji ide uporedo sa hodnikom ([ALONGSIDE_FLIGHTS]), a do njega se ide ukoso preko hola: tačka je prošla hol i ide
     * hodnikom, a koraci su po ubrzanju već stepenice, pravcem kraka, i odredište je na višem spratu ili u drugoj zgradi -> na krak.
     * Teren 23.11.2026 (F 006 -> A2): korisnik ukoso preko hola na krak ka pasareli, a tačka (put 108 % na 30 m hodnika) je hol već prošla
     * i išla hodnikom ka istoku uporedo sa krakom - "Ovde sam" na kraku 7 m; isto 17.11. na dnu kraka (5,6 m).
     */
    private fun flightAlongsideCorridor(point: EdgePoint, azimuthDeg: Float): Boolean {
        val stair = stairs.values.firstOrNull { it.buildingId == place.buildingId && (it.key to place.floor) in ALONGSIDE_FLIGHTS } ?: return false
        if (offFlightStair?.first == stair.key || !walkingCadence()) return false
        val dest = destination ?: return false
        if (dest.buildingId == place.buildingId && dest.floor <= place.floor) return false
        val foot = stair.nodes[place.floor] ?: return false
        if (distance(local(foot.x, foot.y), local(point.x, point.y)) > ALONGSIDE_FLIGHT_M) return false
        val path = pathsOf(stair, place.floor)?.firstOrNull() ?: return false
        val a = local(path[0].x, path[0].y)
        val b = local(path[1].x, path[1].y)
        if (abs(angleDiffDeg(headingOnPlan(azimuthDeg), azimuthOf(b.x - a.x, b.y - a.y))) > TURN_START_DEG) return false
        val scores = recentScores.map { it ?: return false }.sorted()
        if (scores.size < GAIT_STEPS || scores.first() < ALONGSIDE_MIN_SCORE || scores[GAIT_STEPS / 2] < ALONGSIDE_MEDIAN_SCORE) return false
        beginClimb(stair, up = true, GAIT_STEPS.toDouble() / FLIGHT_TREADS, onFlight = true, azimuthDeg)
        return true
    }

    /**
     * Krak naviše blizu ulaza u zgradu ([GAIT_FLIGHTS]), a kompas odmah posle ulaska promašuje: 3 koraka jasno stepenice po ubrzanju
     * ([GAIT_FLIGHT_MIN_SCORE], [GAIT_FLIGHT_MEDIAN_SCORE]), tačka do [GAIT_FLIGHT_M] od dna kraka, pravac do [STAIR_ENTER_GAIT_DEG] od kraka,
     * a odredište je na višem spratu te zgrade -> na krak. Teren 25.11.2026 (Biblioteka -> NTP-117): posle ulaska kompas ~50° pored kraka S2
     * (smer sa senzora se tek vratio), 10 koraka penjanja (znak 0,6-1,2) tačka je išla hodnikom pored stepeništa; četiri "Ovde sam".
     */
    private fun flightByGait(point: EdgePoint, azimuthDeg: Float): Boolean {
        val dest = destination?.takeIf { it.buildingId == place.buildingId && it.floor > place.floor } ?: return false
        val stair = stairs.values.firstOrNull { it.buildingId == dest.buildingId && (it.key to place.floor) in GAIT_FLIGHTS } ?: return false
        if (offFlightStair?.first == stair.key || !walkingCadence()) return false
        val foot = stair.nodes[place.floor] ?: return false
        if (distance(local(foot.x, foot.y), local(point.x, point.y)) > GAIT_FLIGHT_M) return false
        val path = pathsOf(stair, place.floor)?.firstOrNull() ?: return false
        val a = local(path[0].x, path[0].y)
        val b = local(path[1].x, path[1].y)
        if (abs(angleDiffDeg(headingOnPlan(azimuthDeg), azimuthOf(b.x - a.x, b.y - a.y))) > STAIR_ENTER_GAIT_DEG) return false
        val scores = recentScores.map { it ?: return false }.sorted()
        if (scores.size < GAIT_STEPS || scores.first() < GAIT_FLIGHT_MIN_SCORE || scores[GAIT_STEPS / 2] < GAIT_FLIGHT_MEDIAN_SCORE) return false
        beginClimb(stair, up = true, GAIT_STEPS.toDouble() / FLIGHT_TREADS, onFlight = true, azimuthDeg)
        return true
    }

    /**
     * Bočni krak naniže koji u grafu nije stepenište nego HOD ivice od dna kraka naniže do podesta (AMF S1 iz prizemlja: S1-D je
     * spoj hodnika sa oba bočna kraka, krakovi vode do podesta trema ka Kuli). Ivica hodnik - S1-D je kratka (0,5 m), tačka je
     * preskoči i ide krakom kao hodnikom, a sprat se ne menja (teren 12.10.2026: silazak P -> -1 levim krakom, pa srednjim, nije
     * prepoznat; "graf prepoznaje samo jednu stranu stepenica"). Tačka na tim ivicama, korakom niz krak -> silazi tim krakom
     * (varijanta putanje po kraku najbližem tački). Vraća stepenište, varijantu i pređeni deo kraka.
     */
    private fun sideDownFlight(point: EdgePoint, azimuthDeg: Float): Triple<Stair, Int, Double>? {
        val here = local(point.x, point.y)
        for (stair in stairs.values) {
            if (stair.buildingId != place.buildingId || stair.key == offFlightStair?.first) continue
            val foot = stair.downNodes[place.floor] ?: continue
            val variants = pathsOf(stair, place.floor) ?: continue
            if (variants.any(::isStraight) || !onDownChain(stair, foot, point)) continue
            var best: Triple<Int, Double, Double>? = null
            variants.forEachIndexed { i, p ->
                val a = local(p[3].x, p[3].y)
                val b = local(p[2].x, p[2].y)
                val len2 = (b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y)
                if (len2 <= 0.0) return@forEachIndexed
                val t = (((here.x - a.x) * (b.x - a.x) + (here.y - a.y) * (b.y - a.y)) / len2).coerceIn(0.0, 1.0)
                val d = distance(here, PointM(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y)))
                if (best == null || d < best!!.third) best = Triple(i, t, d)
            }
            val (variant, t, _) = best ?: continue
            val p = variants[variant]
            val a = local(p[3].x, p[3].y)
            val b = local(p[2].x, p[2].y)
            // Traka uz zid do vrha kraka (AMF S1 od 16.10.2026) je deo lanca, ali još nije krak.
            if (t <= 0.0 && distance(here, a) > SIDE_FLIGHT_TOP_M) continue
            if (abs(angleDiffDeg(headingOnPlan(azimuthDeg), azimuthOf(b.x - a.x, b.y - a.y))) > STAIR_ENTER_DEG) continue
            return Triple(stair, variant, t)
        }
        return null
    }

    /** Ivica tačke je na putu od dna kraka naniže [foot] ka podestu (ne ka hodniku): HOD ivice do prve sa stepenicima. */
    private fun onDownChain(stair: Stair, foot: Node, point: EdgePoint): Boolean {
        val edge = setOf(point.from.id, point.to.id)
        return corridorsAround(foot, stair.corridor(foot).id).any { first -> downChain(foot, first)?.contains(edge) == true }
    }

    private fun corridorsAround(n: Node, except: String) =
        graph.neighbors(n.id).map { it.first }.filter { it.id != except && it.floor == n.floor && it.type == NodeType.HODNIK }

    /**
     * Ivice lanca od dna kraka [foot] preko [first] do ivice sa stepenicima (bočni krak), ili null ako to nije takav lanac. Svaki
     * bočni krak je svoj lanac: preko čvorova sa jednim nastavkom, do ivice sa stepenicima. Lanac bez nje je hodnik (NTP S3-D ima
     * dva suseda u hodniku - prva verzija je tačku iz hodnika stavila na S3, teren 12.10. ujutru).
     */
    private fun downChain(foot: Node, first: Node): List<Set<String>>? {
        fun chain(prev: Node, n: Node, acc: List<Set<String>>): List<Set<String>>? {
            val here = acc + setOf(setOf(prev.id, n.id))
            if (graph.edge(prev.id, n.id)?.steps == true) return here
            val next = corridorsAround(n, prev.id).singleOrNull() ?: return null
            return if (here.size > MAX_DOWN_CHAIN_EDGES) null else chain(n, next, here)
        }
        return chain(foot, first, emptyList())
    }

    /**
     * Let - okret - let ([StairWalk.floorTurn]) dok tačka nije na stepeništu, a prvi let je počeo do [STAIR_NEAR_M] od
     * stepeništa sa više nivoa -> korisnik je na tom stepeništu (tačka je odlutala: na snimcima je let paralelan
     * hodniku ili grani pored stepeništa - NB P -> I kroz granu prolaza ka Amfiteatrima, AMF S1 duž hodnika).
     */
    private fun stairTurnNearby(azimuthDeg: Float): PlaceReason? {
        if (watch.floorTurn(0, 0) == 0) return null
        // Tačka nije na stepeništu - let posle okreta mora biti duži nego na stepeništu (hod po holu tamo-amo pravcem krakova).
        if (watch.currentRunSteps() < NEAR_SECOND_FLIGHT_STEPS) return null
        val start = watch.flightStart() ?: return null
        fun Stair.distanceTo(p: PointM) = nodesOn(place.floor).minOf { distance(local(it.x, it.y), p) }
        // Pravo stepenište (AMF S2) nema okret - let - okret - let pored njega nije njegov.
        val stair = stairs.values
            .filter { it.buildingId == place.buildingId && place.floor in it.nodes }
            .filter { s -> pathsOf(s, place.floor)?.all(::isStraight) != true }
            // Spirala (Kula) ima svoje pravilo ([spiralNearby]); kruženje hodnikom oko jezgra Kule (strane po ~10 koraka,
            // okreti od 90°) je ovde preko pravila za širok međupodest bilo "sprat".
            .filter { it.key !in SPIRAL_STAIRS }
            .minByOrNull { it.distanceTo(start) }
            ?.takeIf { it.distanceTo(start) <= STAIR_NEAR_M }
            ?: return null
        // Stepenište sa nacrtanim krakovima: oba leta idu pravcem krakova (teren 10.10.2026, NB I sprat: hod popreko na
        // krak, petlja od ~280° po holu, pa hod u smeru kraka - bila je to lažna promena na II sprat).
        if (!flightsAlongStair(stair)) return null
        val climb = Climb(stair, watch).apply { lastHeading = azimuthDeg }
        val stairSteps = watch.stepsSinceFlightStart()
        val reason = changeFloorOnStairs(climb) ?: return null
        // Koraci od početka leta su bili na stepeništu - brojani su punom dužinom.
        lastStepM -= (lastStepM - STAIR_STEP_M) * stairSteps
        this.climb = climb
        watch = StairWalk()
        stepStarts.clear()
        showClimb(climb)
        return reason
    }

    /**
     * Spiralno stepenište ([SPIRAL_STAIRS], Kula): pun krug ([StairWalk.spiral]) koji je počeo do [SPIRAL_NEAR_M] od čvora
     * stepeništa -> sprat više (okret u smeru penjanja) ili niže; tačka na čvoru stepeništa novog sprata, dalje hod kao po
     * hodniku. Teren 18.10.2026: krakovi od 3 i 7 gazišta i okreti od 90° - let - okret - let ništa nije prepoznao, a ivica
     * hodnik - stepenište (0,6 m) je tačka preskakala, pa nije ni ušla na stepenište.
     */
    private fun spiralNearby(azimuthDeg: Float): PlaceReason? {
        val (start, sense) = spiralWatch.spiral() ?: return null
        val at = spiralWatch.positionAt(start) ?: return null
        val startPlace = spiralPlaces.getOrNull(start)?.first ?: return null
        if (!loopOnStairs(spiralPlaces.subList(start, spiralPlaces.size).map { it.second })) return null
        val stair = stairs.values.firstOrNull { s ->
            s.key in SPIRAL_STAIRS && s.buildingId == startPlace.buildingId &&
                s.nodesOn(startPlace.floor).any { distance(meters(startPlace, Offset(it.x, it.y), local = true), at) <= SPIRAL_NEAR_M }
        } ?: return null
        val overshoot = abs(spiralWatch.turnSince(start)) - 360f
        clearSpiral()
        val from = startPlace.floor
        val to = from + if (sense == SPIRAL_STAIRS.getValue(stair.key)) 1 else -1
        val node = stair.nodes[to] ?: return null
        trace?.invoke("stepenište ${stair.key}: pun krug ${if (sense > 0) "u smeru kazaljke" else "suprotno"} -> sprat $to")
        moveTo(node)
        spiralCarry = SpiralCarry(stair, sense, to, overshoot, headingOnPlan(azimuthDeg))
        lastStairChange = StairChange(stair.key, stair.buildingId, from, to, sense, guessed = false)
        stepsSinceStairChange = 0
        // Tačka je na čvoru stepeništa - sledeći korak pravcem prvog kraka ne sme odmah da je vrati na spiralu ([startSpiral]).
        stepsSinceStairExit = 0
        offFlightStair = stair.key to to
        return PlaceReason.STEPENICE
    }

    /**
     * Hod po spiralnom stepeništu ([SpiralPath], Kula): krug od četiri kraka oko okna. [ordered] su uglovi kruga u smeru hoda
     * (naviše kao u JSON-u, naniže obrnuto), [treads] gazišta po kraku u tom smeru. Kojim krakom ide, kaže okret od ulaska
     * ([turn], + = u smeru hoda: naviše u smeru kazaljke): svakih 90° sledeći krak; po kraku tačka ide gazište po korak.
     */
    private class SpiralWalk(
        val stair: Stair,
        val ordered: List<PlanPoint>,
        val treads: List<Int>,
        val up: Boolean,
        val sense: Int,
        var lastHeading: Float,
        val entryRaw: Offset?,
        val entryMatch: MatchedPosition?,
    ) {
        var turn = 0f
        var maxTurn = 0f
        var flight = 0
        var tread = 1

        // Prilaz prvom kraku ([SPIRAL_APPROACH_SCORE]): koraci bez znaka stepenica pre prvog gazišta, i da li je gazište stiglo.
        var approach = 0
        var onTreads = false

        // Sprat je u ovom krugu već promenjen (kraj poslednjeg kraka), pa ga skretanje u sledeći krug ne menja ponovo.
        var landed = false

        // Sprat je bar jednom promenjen (prerano skretanje na prvom kraku više nije pogrešan smer ulaska).
        var changed = false

        // Okret nazad posle promene sprata ([SPIRAL_BACK_DEG]): najmanji okret od tada - odluka čeka (nov krug ili silazak).
        var reversingMin: Float? = null

        // Koraci od početka kruga (ulaska ili podesta sprata) i PDR put tada - za [replayAsCorridor].
        val loopSteps = ArrayList<PendingStep>()

        // Znak stepenica ([StairGait]) uz [loopSteps] - za [descendedLoop].
        val loopScores = ArrayList<Float?>()
        var loopWalked: Pair<Double, Double> = 0.0 to 0.0
    }

    private var spiralWalk: SpiralWalk? = null

    /**
     * Teren 19.10.2026 (kula-up; korisnik: "tačka se nije penjala uz stepenice ... prva tri koraka bi trebala da su paralelno sa
     * smerom u kom se ide iz Kule u AMF"): stepenište je bilo samo pravougaonik, a pun krug je menjao sprat tek na kraju, dok je
     * tačka išla hodnikom (i kroz prolaz u NB). Sada: tačka do [SPIRAL_ENTER_M] od čvora stepeništa, a korak pravcem prvog kraka
     * naviše (ili prvog kraka naniže) -> hod po spirali. Prilaz stepeništu (iz hodnika ka čvoru) ide istim pravcem kao prvi krak
     * naniže, pa se smer menja ako je skretanje na prvom kraku prerano ([spiralStep]).
     */
    private fun startSpiral(azimuthDeg: Float, afterMismatch: Boolean = false, from: MatchedPosition? = match): Boolean {
        if (!afterMismatch && stepsSinceStairExit < STAIR_REENTER_STEPS) return false
        val m = from ?: return false
        val here = local(m.shownX, m.shownY)
        val heading = headingOnPlan(azimuthDeg)
        for ((key, path) in spirals) {
            val stair = stairs[key] ?: continue
            if (stair.buildingId != place.buildingId) continue
            val blocked = offFlightStair == key to place.floor
            if (blocked && stepsAfterPause > SPIRAL_PAUSE_REENTER_STEPS) continue
            val node = stair.nodes[place.floor] ?: continue
            if (distance(local(node.x, node.y), here) > SPIRAL_ENTER_M) continue
            // Samo sa ivice do stepeništa - hodnik oko lifta ide pored njega istim pravcem kao prvi krak (teren 12.10.2026 uveče:
            // hod ka severu pored stepeništa, tačka bi "ušla" na spiralu). Mesto PRE koraka ([from]) i na strani stepeništa te
            // ivice: teren 19.10.2026 uveče - "Ovde sam" na početku prvog kraka (tačka na čvoru stepeništa), a prvi korak naviše
            // (sever) je map-matching već prebacio na hodnik pored stepeništa, pa ulaska nije bilo; tačka je krakom ka istoku
            // otišla u prolaz ka NB-u. Na čvoru hodnika (kraj ivice) je hod pored stepeništa - ne ulazi.
            if (m.point.from.id != node.id && m.point.to.id != node.id) continue
            val other = if (m.point.from.id == node.id) m.point.to else m.point.from
            if (distance(local(node.x, node.y), here) > distance(local(node.x, node.y), local(other.x, other.y)) / 2) continue
            val pts = path.points
            val up = when {
                stair.nodes[place.floor + 1] != null && abs(angleDiffDeg(heading, spiralDir(pts[0], pts[1]))) <= SPIRAL_ENTER_DEG -> true
                !afterMismatch && stair.nodes[place.floor - 1] != null &&
                    abs(angleDiffDeg(heading, spiralDir(pts[pts.size - 1], pts[pts.size - 2]))) <= SPIRAL_ENTER_DEG -> false
                else -> continue
            }
            // Posle silaska sa spirale na ovom spratu ([offFlightStair]) samo posle stajanja i samo nazad, suprotno od dolaska
            // ([reenterAfterPause]).
            if (blocked && !reenterAfterPause(key, up)) continue
            beginSpiral(key, stair, path, up, heading)
            return true
        }
        return false
    }

    /**
     * Ponovo na spiralu sa koje je tačka sišla na ovom spratu ([offFlightStair]): posle stajanja ([SPIRAL_REENTER_PAUSE_NS], najviše
     * [SPIRAL_PAUSE_REENTER_STEPS] koraka posle njega) i u smeru suprotnom od dolaska na sprat ([lastStairChange]). Teren 09.11.2026
     * (k-ii, Kula II): spiralom na II, par koraka u hodnik, ~23 s stajanja kod stepeništa, pa nazad niz spiralu - ulazak je bio
     * blokiran, a kompas uz okno je izmerio samo ~267° okreta (pun krug traži 330°), pa je tačka hodnikom oko jezgra ostala na II i
     * korisnik je na I ručno ispravio. Bez stajanja ostaje blokirano (hod pored stepeništa odmah posle silaska, 19.10.2026).
     * Korak mora da liči na stepenice ([SPIRAL_APPROACH_SCORE]): pre toga je korisnik posle 10 s stajanja napravio 4 sitna koraka
     * ka stepeništu bez znaka (pa još 23 s stajao) - ulazak tada je uzimao pogrešan pravac za početak kruga i sprat je kasnio.
     */
    private fun reenterAfterPause(key: String, up: Boolean): Boolean {
        val change = lastStairChange ?: return false
        if (change.stairKey != key || change.toFloor != place.floor) return false
        val score = recentScores.lastOrNull() ?: return false
        return (change.toFloor > change.fromFloor) != up && score >= SPIRAL_APPROACH_SCORE
    }

    /** Koraci od poslednjeg stajanja ([SPIRAL_REENTER_PAUSE_NS] bez koraka); veliko dok stajanja nije bilo. */
    private var stepsAfterPause = Int.MAX_VALUE / 2

    /**
     * Silazak sa spirale okretom nazad na spratu (posle promene sprata): još [stepsLeft] koraka korak pravcem suprotnim od
     * poslednjeg kraka vraća na spiralu u drugom smeru. Teren 19.10.2026 uveče, Kula II: par koraka u hodnik, okret, pa nazad
     * na stepenište naniže - ulazak sa ivice stepeništa je tu bio blokiran ([offFlightStair]), a sprat je promenio tek pun krug.
     */
    private class SpiralReturn(val walk: SpiralWalk, val floor: Int, var stepsLeft: Int) {
        // Koraci posle poslednjeg gazišta (u hodnik) - isto toliko ih ima nazad do prvog gazišta.
        val pastLanding = (walk.tread - walk.treads[walk.flight.coerceIn(0, 3)]).coerceAtLeast(0)
    }

    private var spiralReturn: SpiralReturn? = null

    private fun returnToSpiral(azimuthDeg: Float): Boolean {
        val r = spiralReturn ?: return false
        val w = r.walk
        val path = spirals[w.stair.key]
        val heading = headingOnPlan(azimuthDeg)
        val last = spiralDir(w.ordered[w.ordered.size - 1], w.ordered[w.ordered.size - 2])
        if (path == null || place != PdrPlace(w.stair.buildingId, r.floor) || --r.stepsLeft < 0) {
            spiralReturn = null
            return false
        }
        if (abs(angleDiffDeg(heading, last)) > SPIRAL_ENTER_DEG) return false
        spiralReturn = null
        offFlightStair = null
        trace?.invoke("stepenište ${w.stair.key}: nazad na spiralu (${r.pastLanding} koraka do prvog gazišta)")
        beginSpiral(w.stair.key, w.stair, path, !w.up, heading)
        spiralWalk?.let { it.tread = 1 - r.pastLanding; showSpiral(it) }
        return true
    }

    /** Pravac (na planu) od [a] do [b]. */
    private fun spiralDir(a: PlanPoint, b: PlanPoint): Float {
        val pa = local(a.x, a.y)
        val pb = local(b.x, b.y)
        return azimuthOf(pb.x - pa.x, pb.y - pa.y)
    }

    private fun beginSpiral(key: String, stair: Stair, path: SpiralPath, up: Boolean, heading: Float) {
        val pts = path.points
        val upSense = SPIRAL_STAIRS[key] ?: 1
        val walk = SpiralWalk(
            stair, if (up) pts else pts.asReversed(), if (up) path.treads else path.treads.asReversed(), up,
            if (up) upSense else -upSense, heading, raw, match,
        )
        // Mesto ulaska već ima ovaj korak (hod) - ponavljaju se samo koraci posle njega.
        walk.loopWalked = walkedX to walkedY
        spiralWalk = walk
        spiralCarry = null
        stashSpiral()
        watch = StairWalk()
        stepStarts.clear()
        trace?.invoke("stepenište $key: spirala ${if (up) "naviše" else "naniže"}")
        showSpiral(walk)
    }

    /** Korak na spiralnom stepeništu: krak po okretu, gazište po korak; kraj kruga menja sprat, hod pravo dalje izlazi. */
    private fun spiralStep(w: SpiralWalk, azimuthDeg: Float, lengthM: Float, timeNs: Long?, stairScore: Float?): PlaceReason? {
        val heading = headingOnPlan(azimuthDeg)
        w.turn += angleDiffDeg(heading, w.lastHeading) * w.sense
        w.lastHeading = heading
        w.maxTurn = maxOf(w.maxTurn, w.turn)
        w.loopSteps += PendingStep(azimuthDeg, lengthM, 0, timeNs)
        w.loopScores += stairScore
        val (dx, dy) = stepVector(place, azimuthDeg, STAIR_STEP_M)
        walkedX += dx
        walkedY += dy
        // Posle promene sprata, na prvim kracima sledećeg kruga, okret nazad je ili šetanje smera telefona u mestu (teren 19.10.2026
        // uveče, Kula I: zastao i gledao Mapu, smer 3 -> 120 -> 26° kroz slabe korake, pa dalje krug naviše) ili silazak (teren
        // 20.10.2026, Kula II: odmah nazad niz spiralu - okret je pri tome prošao pravac prvog kraka, pa je ranije pravilo "nov krug"
        // tu vratilo tačku naviše, a II -> I -> P je dao samo jedan sprat). Odluka čeka: dalje nazad - silazak, opet napred - nov krug.
        val reversingMin = w.reversingMin
        if (reversingMin != null || (w.changed && !w.landed && w.turn < w.maxTurn - SPIRAL_BACK_DEG)) {
            val min = minOf(reversingMin ?: w.turn, w.turn)
            w.reversingMin = min
            val first = spiralDir(w.ordered[0], w.ordered[1])
            if (w.maxTurn - w.turn >= SPIRAL_DESCENT_BACK_DEG && w.stair.nodes[place.floor - if (w.up) 1 else -1] != null) {
                trace?.invoke("stepenište ${w.stair.key}: okret nazad posle promene sprata - silazak")
                val path = spirals.getValue(w.stair.key)
                val back = w.maxTurn - w.turn
                beginSpiral(w.stair.key, w.stair, path, !w.up, heading)
                spiralWalk?.let { d ->
                    d.changed = true
                    d.turn = back
                    d.maxTurn = back
                    d.flight = Math.floorDiv((back + 45f).toInt(), 90).coerceAtMost(3)
                    showSpiral(d)
                }
                return null
            }
            if (w.turn >= min + SPIRAL_RESUME_DEG) {
                w.reversingMin = null
                trace?.invoke("stepenište ${w.stair.key}: okret nazad posle promene sprata - nov krug")
                // Okret se meri od pravca prvog kraka, ne od ovog koraka (krak po tome gde je sada smer: 19.10. već drugi krak).
                val t = angleDiffDeg(heading, first) * w.sense
                w.turn = if (t < -45f) t + 360f else t
                w.maxTurn = w.turn
                w.flight = Math.floorDiv((w.turn + 45f).toInt(), 90).coerceIn(0, 3)
                w.tread = 1
                w.landed = false
                w.loopSteps.clear()
                w.loopScores.clear()
                w.loopWalked = walkedX to walkedY
                showSpiral(w)
                return null
            } else {
                showSpiral(w)
                return null
            }
        }
        if (w.turn < w.maxTurn - SPIRAL_BACK_DEG) {
            // Izašao na sprat posle penjanja i okreće se nazad -> nekoliko koraka sme odmah niz spiralu ([spiralReturn]). Samo posle
            // penjanja: posle silaska u prizemlje Kule korisnik je skrenuo u hodnik ka severu pored stepeništa (pravac prvog kraka
            // naviše) - to bi bilo lažno penjanje (replay 19.10. uveče).
            if (w.landed && w.up && w.stair.nodes[place.floor - 1] != null) {
                trace?.invoke("stepenište ${w.stair.key}: okret nazad na spratu")
                leaveSpiral(w)
                spiralReturn = SpiralReturn(w, place.floor, SPIRAL_RETURN_STEPS)
                returnToSpiral(azimuthDeg)
                return null
            }
            trace?.invoke("stepenište ${w.stair.key}: okret nazad - silazi sa spirale")
            if (descendedLoop(w)) return leaveSpiralBelow(w)
            if (w.up && !w.changed && w.flight < 2 && w.stair.nodes[place.floor - 1] != null && looksLikeDescent(w)) {
                replayAsDescent(w)?.let { return it.reason }
            }
            return if (w.flight < 2) replayAsCorridor(w) else leaveSpiral(w)
        }
        var reason: PlaceReason? = null
        val k = Math.floorDiv((w.turn + 45f).toInt(), 90)
        if (k > w.flight) {
            // Prerano skretanje na prvom kraku: to je bio prilaz stepeništu, a ne krak (prilaz iz hodnika ide pravcem prvog kraka
            // naniže, pa skretanje ka prvom kraku naviše) - nazad gde je ušao i ponovo ulazak ovim korakom.
            if (w.flight == 0 && !w.changed && w.tread < (w.treads[0] + 1) / 2) {
                trace?.invoke("stepenište ${w.stair.key}: prerano skretanje - drugi smer")
                spiralWalk = null
                raw = w.entryRaw
                match = w.entryMatch
                if (startSpiral(azimuthDeg, afterMismatch = true)) return null
                return null
            }
            w.flight = k
            w.tread = 1
            if (w.flight >= 4) {
                if (!w.landed) reason = spiralFloor(w)
                w.flight -= 4
                w.turn -= 360f
                w.maxTurn -= 360f
                w.landed = false
                if (reason == null && spiralWalk == null) return leaveSpiral(w)
            }
        } else {
            if (approachStep(w, stairScore)) {
                if (w.approach <= SPIRAL_APPROACH_STEPS) {
                    showSpiral(w)
                    return null
                }
                trace?.invoke("stepenište ${w.stair.key}: ${w.approach} koraka bez stepenica - nije na spirali")
                return replayAsCorridor(w)
            }
            w.tread++
            if (w.flight == 3 && w.tread > w.treads[3] && !w.landed) {
                reason = spiralFloor(w)
                w.landed = true
                if (spiralWalk == null) return leaveSpiral(w)
            }
            val overrun = when {
                w.landed -> SPIRAL_LANDING_OVERRUN_STEPS
                // Prvi krak posle promene sprata: hodnik uz stepenište ide istim pravcem (izlazak u hodnik ka severu, 18.10.).
                w.changed && w.flight == 0 -> SPIRAL_OVERRUN_AFTER_FLOOR_STEPS
                else -> SPIRAL_OVERRUN_STEPS
            }
            if (w.tread > w.treads[w.flight] + overrun) {
                trace?.invoke("stepenište ${w.stair.key}: hod pravo posle kraka - silazi sa spirale")
                if (w.landed) return leaveSpiral(w) ?: reason
                if (descendedLoop(w)) return leaveSpiralBelow(w)
                return (if (w.flight < 2) replayAsCorridor(w) else leaveSpiral(w)) ?: reason
            }
        }
        showSpiral(w)
        return reason
    }

    /**
     * Korak na prvom kraku pre prvog gazišta bez znaka stepenica - prilaz, ne gazište ([SpiralWalk.approach]). Teren 28.10.2026,
     * Kula I -> P: "Ovde sam" ~3 m pre prvog stepenika, 5 koraka po podestu (znak −0,65..0,04), pa 7 gazišta (0,45-1,03) - brojani
     * kao 11 gazišta prvog kraka od 7, krak "završen" pre skretanja, tačka je sišla sa spirale u prolaz ka NB-u.
     */
    private fun approachStep(w: SpiralWalk, stairScore: Float?): Boolean {
        if (w.flight != 0 || w.changed || w.onTreads || stairScore == null) return false
        if (stairScore >= SPIRAL_APPROACH_SCORE) {
            w.onTreads = true
            return false
        }
        w.approach++
        return true
    }

    /**
     * Silazak bez punog okreta: krug naniže od bar tri kraka po broju koraka ([SpiralWalk.treads]), a koraci kruga po ubrzanju liče
     * na stepenice ([DESCENT_STAIR_SCORE], medijana; bar pola koraka sa znakom). Teren 27.10.2026, Kula I -> P: 22 koraka niz
     * stepenice (znak ~1,2), ali kompas uz okno je izmerio samo ~224° okreta (treći krak se "vukao" 157 -> 224°), pa je okret
     * nazad pri izlasku u hol bio "silazi sa spirale" na I spratu. Hod hodnikom oko jezgra (kula-ring) nema znak stepenica.
     */
    private fun descendedLoop(w: SpiralWalk): Boolean {
        if (w.up || w.landed || w.flight < 2 || w.loopSteps.size < w.treads.take(3).sum()) return false
        val scores = w.loopScores.filterNotNull().sorted()
        if (scores.size * 2 < w.loopScores.size) return false
        return scores[scores.size / 2] >= DESCENT_STAIR_SCORE
    }

    /**
     * U punom krugu ima koraka koji po ubrzanju liče na stepenice ([SPIRAL_LOOP_STAIR_SCORE], [SPIRAL_LOOP_STAIR_STEPS]; bez znaka za
     * bar pola koraka - ne zna se, kao ranije). Teren 28.10.2026, Kula II: korisnik je posle dolaska na II šetao hodnikom uz jezgro
     * i okretao se (znak −0,95..0,69, samo jedan korak >= 0,5), okret ~350° suprotno od kazaljke je bio "pun krug" -> I sprat 15 s
     * pre pravog silaska (znak 0,6-1,6).
     */
    private fun loopOnStairs(scores: List<Float?>): Boolean {
        val known = scores.filterNotNull()
        if (known.size * 2 < scores.size) return true
        return known.count { it >= SPIRAL_LOOP_STAIR_SCORE } >= SPIRAL_LOOP_STAIR_STEPS
    }

    /**
     * Koraci kruga (bar [SPIRAL_DESCENT_KNOWN_STEPS] sa znakom, bar pola koraka) po ubrzanju liče na silazak: medijana znaka bar
     * [DESCENT_STAIR_SCORE].
     */
    private fun looksLikeDescent(w: SpiralWalk): Boolean {
        val scores = w.loopScores.filterNotNull().sorted()
        if (scores.size < SPIRAL_DESCENT_KNOWN_STEPS || scores.size * 2 < w.loopScores.size) return false
        return scores[scores.size / 2] >= DESCENT_STAIR_SCORE
    }

    /** Ishod [replayAsDescent] (razlog može biti null i kad je krug ponovljen naniže). */
    private class Replayed(val reason: PlaceReason?)

    /**
     * Krug naviše se na prvim kracima okrenuo unazad, a koraci liče na silazak ([looksLikeDescent]): to je bio silazak - ulazak je
     * uzeo krak naviše jer je prvi korak (prilaz, sa podesta) išao bliže njegovom pravcu. Teren 09.11.2026 (Kula I -> P posle "Ovde
     * sam" na dnu spirale): prvi korak 33° (krak naviše 0°, naniže 90°), pa 52, 66, 76-81° (znak 1,1-1,7), pa skretanje suprotno
     * od kazaljke - "okret nazad", tačka je hodnikom otišla u prolaz ka NB-u. Krug naniže se ponovi od prvog koraka bliže pravcu
     * prvog kraka naniže od 45° (raniji koraci su prilaz), sa okretom merenim od pravca tog kraka. null: nema takvog koraka.
     */
    private fun replayAsDescent(w: SpiralWalk): Replayed? {
        val path = spirals[w.stair.key] ?: return null
        val pts = path.points
        val down = spiralDir(pts[pts.size - 1], pts[pts.size - 2])
        val from = w.loopSteps.indexOfFirst { abs(angleDiffDeg(headingOnPlan(it.azimuthDeg), down)) < SPIRAL_DESCENT_START_DEG }
        if (from < 0) return null
        spiralWalk = null
        raw = w.entryRaw
        match = w.entryMatch
        walkedX = w.loopWalked.first
        walkedY = w.loopWalked.second
        trace?.invoke("stepenište ${w.stair.key}: krug unazad liči na silazak - ${w.loopSteps.size - from} koraka spiralom naniže")
        beginSpiral(w.stair.key, w.stair, path, up = false, heading = down)
        var reason: PlaceReason? = null
        for (i in from until w.loopSteps.size) {
            val s = w.loopSteps[i]
            val d = spiralWalk
            val r = if (d != null) spiralStep(d, s.azimuthDeg, s.lengthM, s.timeNs, w.loopScores.getOrNull(i)) else step(s.azimuthDeg, s.lengthM, 0, s.timeNs)
            r?.let { reason = it }
        }
        return Replayed(reason)
    }

    /** [descendedLoop]: sprat niže, pa silazak sa spirale na hodnik tog sprata. */
    private fun leaveSpiralBelow(w: SpiralWalk): PlaceReason? {
        trace?.invoke("stepenište ${w.stair.key}: krug naniže po koracima (${w.loopSteps.size}, okret ${w.maxTurn.toInt()}°)")
        val reason = spiralFloor(w)
        return leaveSpiral(w) ?: reason
    }

    /** Kraj kruga: sprat više ili niže (null ako ga nema - silazi sa spirale). */
    private fun spiralFloor(w: SpiralWalk): PlaceReason? {
        val from = place.floor
        val to = from + if (w.up) 1 else -1
        if (w.stair.nodes[to] == null) {
            spiralWalk = null
            return null
        }
        place = PdrPlace(w.stair.buildingId, to)
        w.changed = true
        spiralStash = null
        w.loopSteps.clear()
        w.loopScores.clear()
        w.loopWalked = walkedX to walkedY
        trace?.invoke("stepenište ${w.stair.key}: spirala -> sprat $to")
        lastStairChange = StairChange(w.stair.key, w.stair.buildingId, from, to, w.sense, guessed = false)
        stepsSinceStairChange = 0
        return PlaceReason.STEPENICE
    }

    /** Silazak sa spirale: tačka na najbliži hodnik sprata (od mesta na spirali); na isto stepenište ne ulazi odmah opet. */
    private fun leaveSpiral(w: SpiralWalk): PlaceReason? {
        spiralWalk = null
        stepsSinceStairExit = 0
        offFlightStair = w.stair.key to place.floor
        val r = raw ?: return null
        match = matcherFor(place)?.start(r.x, r.y, corridorOnly = true)
        clearSpiral()
        watch = StairWalk()
        return null
    }

    /**
     * Sišao sa spirale pre trećeg kraka kruga: nije se penjao, nego je hodao pored stepeništa - pravac hodnika uz stepenište
     * je isti kao prva dva kraka (teren 19.10.2026, Kula I sprat: sa podesta severno pa istočno ka prolazu u NB, kao prvi i drugi
     * krak sledećeg kruga). Tačka na početak kruga (mesto ulaska ili podest sprata), a koraci od tada se ponove kao hod.
     */
    private fun replayAsCorridor(w: SpiralWalk): PlaceReason? {
        spiralWalk = null
        stepsSinceStairExit = 0
        offFlightStair = w.stair.key to place.floor
        if (w.changed) {
            val node = w.stair.nodes.getValue(place.floor)
            raw = Offset(node.x, node.y)
            match = matcherFor(place)?.start(node.x, node.y, corridorOnly = true)
        } else {
            raw = w.entryRaw
            match = w.entryMatch
        }
        walkedX = w.loopWalked.first
        walkedY = w.loopWalked.second
        if (w.changed) clearSpiral() else restoreSpiral()
        watch = StairWalk()
        trace?.invoke("stepenište ${w.stair.key}: nije na spirali - ${w.loopSteps.size} koraka hodnikom")
        var reason: PlaceReason? = null
        for (s in w.loopSteps.toList()) step(s.azimuthDeg, s.lengthM, 0, s.timeNs)?.let { reason = it }
        return reason
    }

    /** Tačka na kraku spirale: [SpiralWalk.tread] gazišta od početka kraka (na kraju kraka - ugao - čeka okret). */
    private fun showSpiral(w: SpiralWalk) {
        val f = w.flight.coerceIn(0, 3)
        val n = w.treads[f]
        val t = w.tread.coerceIn(0, n).toFloat() / n
        val a = w.ordered[f]
        val b = w.ordered[f + 1]
        raw = Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
        match = null
    }

    /**
     * Letovi koje je poslednji [StairWalk.floorTurn] prepoznao paralelni su krakovima stepeništa [stair] (do
     * [FLIGHT_AXIS_DEG], u bilo kom smeru). Stepenište bez crteža krakova nema pravac - tu je uvek true.
     */
    private fun flightsAlongStair(stair: Stair, walk: StairWalk = watch, toleranceDeg: Float = FLIGHT_AXIS_DEG): Boolean {
        val path = pathsOf(stair, place.floor)?.firstOrNull() ?: return true
        val (a, b) = walk.flightHeadings ?: return true
        val from = local(path[0].x, path[0].y)
        val to = local(path[1].x, path[1].y)
        val axis = azimuthOf(to.x - from.x, to.y - from.y)
        fun parallel(heading: Float) = abs(angleDiffDeg(headingOnPlan(heading), axis)).let { it <= toleranceDeg || it >= 180 - toleranceDeg }
        return parallel(a) && parallel(b)
    }

    /** Korak na stepeništu: kratak, okret se sabira; okret na podestu menja sprat, hod ka hodniku izlazi sa stepeništa. */
    private fun climbStep(climb: Climb, azimuthDeg: Float, redoSteps: Int, timeNs: Long?, stairScore: Float?): PlaceReason? {
        climb.walk.step(azimuthDeg, redoSteps, timeNs)
        climb.scores.addLast(stairScore)
        if (climb.scores.size > GAIT_STEPS) climb.scores.removeFirst()
        climb.steps += PendingStep(azimuthDeg, walkStepM, 0, timeNs)
        val (dx, dy) = stepVector(place, azimuthDeg, STAIR_STEP_M)
        walkedX += dx
        walkedY += dy
        climb.tapCheck?.let { check ->
            check += angleDiffDeg(headingOnPlan(azimuthDeg), flightPlanDeg(climb)) to stairScore
            if (check.size >= TAP_CHECK_STEPS) {
                val known = check.mapNotNull { it.second }
                val byGait = !climb.up && known.size >= GAIT_STEPS && known.count { it >= DESCENT_START_SCORE } >= GAIT_START_STEPS
                val confirmed = if (climb.tapLanding) {
                    tapLandingConfirmed(climb, check, byGait) ?: return@let
                } else {
                    byGait || check.all { abs(it.first) <= TAP_CHECK_DEG } || turnToSecondFlight(climb, check) ?: return@let
                }
                climb.tapCheck = null
                if (!confirmed) {
                    trace?.invoke("stepenište ${climb.stair.key}: posle dodira nije na kraku - nazad na sprat")
                    return backToCorridor(climb)
                }
            }
        }
        val path = pathOf(climb)
        if (path != null && offFlight(climb, azimuthDeg)) {
            trace?.invoke("stepenište ${climb.stair.key}: koraci van kraka - nazad u hodnik")
            return backToCorridor(climb)
        }
        if (path != null) return if (isStraight(path)) straightStep(climb, azimuthDeg) else pathStep(climb, azimuthDeg)
        climb.offsetX += dx
        climb.offsetY += dy
        val r = hypot(climb.offsetX, climb.offsetY)
        if (r > STAIR_RADIUS_M) {
            climb.offsetX *= STAIR_RADIUS_M / r
            climb.offsetY *= STAIR_RADIUS_M / r
        }
        val reason = changeFloorOnStairs(climb)
        // Posle promene sprata ravan hod po ubrzanju je hodnik i kad ide pravcem leta (teren 29.10.2026, F I -> II: hodnik II
        // se nastavlja pravcem poslednjeg kraka, tačka je 12 koraka stajala na stepeništu dok je korisnik išao ka 208).
        val flat = climb.changes > 0 && gaitBelow(climb, DESCENT_FLAT_SCORE)
        if (reason == null && climb.walk.leaves(towardCorridorM(climb), STAIR_EXIT_M, flat)) {
            leaveStairs(climb)
            return null
        }
        if (reason == null && flat) {
            stairGateAhead(climb)?.let {
                climb.exitGate = it
                leaveStairs(climb)
                return null
            }
        }
        showClimb(climb)
        return reason
    }

    /**
     * Stepenište bez crteža krakova, posle promene sprata: ravan hod (bar [STAIR_GATE_RUN_STEPS] koraka) ka prolazu u drugu
     * zgradu blizu stepeništa (do [STAIR_GATE_M]) - izlazak na vrata prolaza: ivica (čvor pre prolaza, čvor prolaza); inače
     * null. Teren 29.10.2026, F II -> I -> pasarela: pasarela je sa podesta, na suprotnu stranu od hodnika, pa ni hod niz nju
     * nije bio "ka hodniku" - tačka je 30 s stajala na stepeništu, dok je korisnik prešao pasarelu i stigao do S1 u AMF-u.
     */
    private fun stairGateAhead(climb: Climb): Pair<Node, Node>? {
        val (count, azimuth) = climb.walk.currentRun() ?: return null
        if (count < STAIR_GATE_RUN_STEPS) return null
        val heading = headingOnPlan(azimuth)
        val s = climb.stair.nodes[place.floor] ?: return null
        val from = local(s.x, s.y)
        val corridor = climb.stair.corridor(s)
        fun offBy(n: Node): Float {
            val p = local(n.x, n.y)
            return abs(angleDiffDeg(heading, azimuthOf(p.x - from.x, p.y - from.y)))
        }
        val gate = gateways[place].orEmpty().filter { !it.viaFlight }.map { it.node }
            .filter { distance(from, local(it.x, it.y)) <= STAIR_GATE_M && offBy(it) <= STAIR_GATE_DEG && offBy(it) < offBy(corridor) }
            .minByOrNull(::offBy) ?: return null
        val inner = innerOf(gate) ?: return null
        trace?.invoke("stepenište ${climb.stair.key}: ravan hod ka prolazu ${gate.id}")
        return inner to gate
    }

    /** Korak na prvom kraku (pre promene sprata) i već [OFF_FLIGHT_STEPS] koraka zaredom dalje od [OFF_FLIGHT_DEG] od kraka. */
    private fun offFlight(c: Climb, azimuthDeg: Float): Boolean {
        if (c.changes > 0 || c.part != ClimbPart.FIRST || c.entryMatch == null) return false
        // Krak je (skoro) pređen - skretanje je okret na međupodestu, ne hod pored stepeništa. Do 15.10.2026 je tu stizao samo
        // posle okreta ([advanceOnPath]); kad prvi krak čeka ubrzanje ([holdsDescent]), smer kraka se meri tek na kraku i okret
        // na međupodestu (NTP 12.10.2026: 70° -> 30° -> 10°) je prvo prešao ovaj prag - tačka je vraćena u hodnik.
        if (c.progress >= FULL_FLIGHT_TURN_AT) return false
        val off =abs(angleDiffDeg(headingOnPlan(azimuthDeg), flightPlanDeg(c)))
        // Silazak po znaku ubrzanja: kompas u stepeništu ume da promaši i 60° ([STAIR_ENTER_GAIT_DEG]).
        val gaitDown = !c.up && gaitDescends(c.scores) && off <= STAIR_ENTER_GAIT_DEG
        c.offFlight = if (off > OFF_FLIGHT_DEG && !gaitDown) c.offFlight + 1 else 0
        return c.offFlight >= OFF_FLIGHT_STEPS
    }

    /**
     * Nije bio na kraku ([offFlight]) - hodao je hodnikom pored stepeništa: tačka se vraća gde je bila pri ulasku, a koraci od
     * tada se ponove kao hod hodnikom. Na isto stepenište ne ulazi dok se ne udalji [OFF_FLIGHT_CLEAR_M].
     */
    private fun backToCorridor(c: Climb): PlaceReason? {
        climb = null
        stepStarts.clear()
        // Dodir na međupodestu: okret ka drugom kraku je možda već promenio sprat pre provere - nazad na sprat dodira.
        val restored = c.tapPlace?.takeIf { c.tapLanding && it != place }?.also {
            place = it
            lastStairChange = null
        }
        offFlightStair = c.stair.key to place.floor
        descentBounce = null
        watch = StairWalk()
        raw = c.entryRaw
        match = c.entryMatch
        walkedX = c.entryWalked.first
        walkedY = c.entryWalked.second
        var reason: PlaceReason? = null
        var walked = 0f
        for (s in c.steps) {
            step(s.azimuthDeg, s.lengthM, 0, s.timeNs)?.let { reason = it }
            walked += lastStepM
        }
        // "Pređeno": koraci na stepeništu su već brojani kao gazište, a ponovljeni su punom dužinom.
        lastStepM = walked - STAIR_STEP_M * (c.steps.size - 1)
        // Posle ponovljenih koraka (oni ne broje [descendAfterBounce]).
        if (!c.up && climb == null && offFlightStair == c.stair.key to place.floor) descentBounce = DescentBounce(c.stair.key, place.floor)
        return reason ?: restored?.let { PlaceReason.STEPENICE }
    }

    /**
     * Korak na stepeništu sa krakovima: tačka ide putanjom (krak, međupodest, drugi krak, podest sprata). Na kraku
     * [FLIGHT_TREADS] koraka do kraja, na podestu srazmerno okretu (meri ga žiroskop - i kad kompas promašuje). Sprat
     * menja [StairWalk] (let - okret - let), kao i bez krakova.
     */
    private fun pathStep(climb: Climb, azimuthDeg: Float): PlaceReason? {
        val turn = climb.lastHeading?.let { angleDiffDeg(azimuthDeg, it) } ?: 0f
        climb.lastHeading = azimuthDeg
        val reason = changeFloorOnStairs(climb)
        if (reason == null && advanceOnPath(climb, azimuthDeg, turn)) {
            leaveStairs(climb)
            return null
        }
        if (climb.restartWalk) {
            // Posle dolaska iz prolaza: na podestu sprata, okret ka sledećem kraku je završen - dalje kao ulazak na krak naviše.
            this.climb = Climb(climb.stair, StairWalk(), sense = climb.sense).apply {
                up = climb.up
                part = climb.part
                progress = climb.progress
                flightHeading = climb.flightHeading
                lastHeading = climb.lastHeading
                variant = climb.variant
            }.also { it.walk.markStairStart() }
            showClimb(this.climb!!)
            return reason
        }
        showClimb(climb)
        return reason
    }

    /**
     * Korak na pravom stepeništu (AMF S2: dva kraka u nizu, bez okreta - [StairWalk] ga ne vidi): tačka ide celom putanjom
     * ([FLIGHT_TREADS] koraka po kraku), a sprat se menja posle tri četvrtine puta. Okret nazad ili hod dalje od kraja ->
     * silazi sa stepeništa.
     */
    private fun straightStep(c: Climb, azimuthDeg: Float): PlaceReason? {
        c.lastHeading = azimuthDeg
        if (c.flightHeading == null && abs(angleDiffDeg(headingOnPlan(azimuthDeg), flightPlanDeg(c))) > NOT_ON_FLIGHT_DEG) {
            c.progress = 0.0
            leaveStairs(c)
            return null
        }
        val ref = c.flightHeading ?: azimuthDeg.also { c.flightHeading = it }
        val off = angleDiffDeg(azimuthDeg, ref)
        if (abs(off) > TURN_DONE_DEG) {
            // Okrenuo se nazad - silazi tamo gde je (na spratu na kome je tačka).
            leaveStairs(c)
            return null
        }
        if (abs(off) <= STRAIGHT_STEP_DEG) c.flightHeading = normalizeDeg(ref + off * 0.3f)
        if (c.progress >= 1.0 && ++c.straight >= EXIT_OVERFLOW_STEPS) {
            leaveStairs(c)
            return null
        }
        c.progress = (c.progress + 1.0 / (2 * treads(c))).coerceAtMost(1.0)
        var reason: PlaceReason? = null
        if (!c.changedInLeg && c.progress >= STRAIGHT_CHANGE_AT) {
            val from = place.floor
            val to = from + if (c.up) 1 else -1
            if (to in c.stair.nodes) {
                c.changedInLeg = true
                c.changes++
                place = PdrPlace(place.buildingId, to)
                lastStairChange = StairChange(c.stair.key, c.stair.buildingId, from, to, turn = 0, guessed = false)
                stepsSinceStairChange = 0
                reason = PlaceReason.STEPENICE
            }
        }
        showClimb(c)
        return reason
    }

    /** Pomera tačku po putanji stepeništa; true = korisnik silazi sa stepeništa (na mestu koje je [showClimb] postavio). */
    private fun advanceOnPath(c: Climb, heading: Float, turn: Float): Boolean {
        when (c.part) {
            ClimbPart.FIRST, ClimbPart.SECOND -> {
                // Iz prolaza na međupodest pa okret ka kraku (F-blok 31.10.2026: sa pasarele levo za 90°, 4-5 koraka): tačka
                // čeka na početku kraka dok smer ne legne na krak.
                // Čeka i dok se okret ka kraku nastavlja (korak bliže kraku za više od [STRAIGHT_STEP_DEG]): teren 08.11.2026 (pasarela ->
                // F I -> III) - smer kraka uzet usred okreta (307°, krak ~260°), pa je nastavak okreta na kraku uzet za okret na podestu
                // sprata i tačka je izašla na I sprat dok se korisnik penjao na II.
                c.approach?.let { flight ->
                    if (turnedBack(c, heading)) return true
                    val off = angleDiffDeg(heading, flight)
                    val turning = abs(off) > TURN_START_DEG || (abs(turn) > STRAIGHT_STEP_DEG && off * turn < 0)
                    if (turning && ++c.approachSteps <= APPROACH_STEPS) return false
                    c.approach = null
                    c.flightHeading = heading
                }
                // Prvi korak sa dna kraka nazad ka hodniku (stigao do stepeništa i vratio se; ili iz prolaza preko
                // međupodesta ka holu) - nije na kraku. Prag je širok: kompas u zgradi promaši i 50°.
                if (c.flightHeading == null && c.part == ClimbPart.FIRST && !onFlight(c, heading)) {
                    c.progress = 0.0
                    return true
                }
                if (holdsDescent(c) || holdsPassageDescent(c)) {
                    // Još hoda po podestu sprata ka kraku (ili se okreće ka njemu): tačka čeka na vrhu kraka.
                    c.flightHeading = heading
                    return false
                }
                val ref = c.flightHeading ?: heading.also { c.flightHeading = it }
                val off = angleDiffDeg(heading, ref)
                // Prvi koraci prvog kraka, a okret kojim je ušao na krak se nastavlja: smer kraka prati okret. Teren 12.11.2026 (NB I ->
                // stakleni prolaz ka A1): smer kraka je uzet usred okreta sa podesta sprata (27°, krak ~340°), pa je hod pravo kroz
                // međupodest u prolaz (329°, 58° od 27°) proglašen okretom na međupodestu i tačka je vraćena na vrh kraka. Samo silazak:
                // pri penjanju je pogrešan krak (okret na podestu sprata ka kraku naniže, replay 08.10. i 12.10.) ovim ostajao bez
                // "okreta na međupodestu" koji ga je ranije vraćao.
                if (!c.up && c.part == ClimbPart.FIRST && c.progress <= LANDING_TURN_TAIL_PROGRESS && abs(off) > STRAIGHT_STEP_DEG &&
                    abs(off) <= TURN_START_DEG && off * turn > 0
                ) {
                    c.flightHeading = heading
                }
                if (abs(off) <= TURN_START_DEG) {
                    if (!c.up && (c.part == ClimbPart.SECOND || c.descentStarted)) {
                        // Silazak: koraci pravo već liče na ravan hod - sišao je pre očekivanog broja gazišta (posle drugog kraka
                        // podest sprata, hodnik; posle prvog podest sa prolazom pravo - AMF S1 trem ka Kuli, 04.10.2026); na
                        // poslednjem kraku i dalje liče na stepenice - krak je duži nego što se računa, još ne izlazi.
                        // Ne sa pasarele niz krak F-bloka: znak na njemu je bio ravan svih 13 gazišta (teren 25.11.2026).
                        // Ni iz trema niz srednji krak AMF S1 (rano "sišao" je samo za krak bez prolaza): teren 27.11.2026 (Kula -> trem ->
                        // Biblioteka) tri koraka sa znakom −0,1..−0,7 posle 5 od 13 gazišta - izlazak, tačka 9 m iza vrata Biblioteke
                        // ispred korisnika. U svih 6 silazaka trem -> AMF −1 sa oznakom kod Biblioteke tačka je bila ispred (2,7-10 m).
                        val gaitKnown = !c.fromPassage || c.stair.key in PASSAGE_HOLD_STAIRS
                        if (c.progress < 1.0 && c.progress >= DESCENT_FLAT_MIN_PROGRESS && !c.fromPassage && gaitBelow(c, DESCENT_FLAT_SCORE)) {
                            c.progress = 1.0
                            c.straight = EXIT_OVERFLOW_STEPS - 1
                        } else if (c.part == ClimbPart.SECOND && c.progress >= 1.0 && gaitKnown && c.extraTreads < DESCENT_EXTRA_TREADS &&
                            gaitAtLeast(c, DESCENT_STAIR_SCORE)
                        ) {
                            c.extraTreads++
                            return false
                        }
                    }
                    // Smer kraka prati samo korake pravo - inače bi pri postepenom okretu (NTP 05.10.2026: 15° po koraku)
                    // išao za okretom i okret nikad ne bi prešao TURN_START_DEG.
                    if (abs(off) <= STRAIGHT_STEP_DEG) c.flightHeading = normalizeDeg(ref + off * 0.3f)
                    if (c.part == ClimbPart.SECOND && !c.changedInLeg && ++c.secondSteps >= SECOND_FLIGHT_NO_CHANGE_STEPS) {
                        // Okret nije bio međupodest (vratio se istim krakom) - nazad na podest sprata sa koga je krenuo.
                        trace?.invoke("stepenište ${c.stair.key}: drugi krak bez promene sprata - vratio se")
                        c.part = ClimbPart.FIRST
                        c.progress = 0.0
                        return true
                    }
                    if (c.progress < 1.0) {
                        c.progress = (c.progress + 1.0 / treads(c)).coerceAtMost(1.0)
                        return false
                    }
                    if (stillOnFlight(c)) {
                        c.extraTreads++
                        return false
                    }
                    c.straight++
                    // Na kraju prvog kraka pravo dalje u prolaz sa podesta (AMF S1: niz krak u trem ka Kuli).
                    if (c.part == ClimbPart.FIRST && c.straight >= EXIT_OVERFLOW_STEPS) {
                        gateAhead(c)?.let {
                            c.exitGate = it
                            c.exitAhead = true
                            // Okret na vratima ([turnAtGate]) se meri od smera kraka: korak izlaska je možda već deo okreta.
                            c.gateTurned = off
                            return true
                        }
                    }
                    // Kraj kraka naniže, a okret ka prolazu sa strane međupodesta je postepen (do [STRAIGHT_STEP_DEG] po koraku -
                    // smer kraka ga prati, pa okret ne pređe [TURN_START_DEG] i nikad nije "međupodest"). Teren 02.11.2026, F I ->
                    // pasarela: ~6° po koraku, tačka je posle 10 koraka "prvi krak predug" vraćena u hol I sprata.
                    if (c.part == ClimbPart.FIRST && !c.up && c.straight > 0 && sideGate(c) != null) {
                        sideGateDown(c, heading)?.let {
                            exitToSideGate(c, it)
                            return true
                        }
                    }
                    return when (c.part) {
                        // Drugi krak je gotov, a hoda dalje pravo - podest sprata, hodnik. Krak mora da traje koliko i stvarni:
                        // NTP silazak 09.10.2026 sa 12 gazišta - postepen okret ka sledećem kraku (6-14° po koraku) je počeo
                        // posle kraja kraka, brojan je kao hod pravo i tačka je izašla sa stepeništa (I -> P nije prepoznato);
                        // sa 14 ([FLIGHT_TREADS_BY_BUILDING]) okret počinje na kraku. Strože pravilo (svaki korak do 10°)
                        // je kvarilo izlazak u hodnik NB I sprata (okret ~37° kroz 6 koraka, poslednji korak 10,4°).
                        // Sa pasarele niz krak F-bloka (broj gazišta tačan, 24. i 25.11.2026) odmah - dalje je hol, ukoso ka hodniku.
                        ClimbPart.SECOND -> c.straight >= if (c.up || c.stair.key in PASSAGE_HOLD_STAIRS || !c.fromPassage) EXIT_OVERFLOW_STEPS else 1
                        // Prvi "krak" duži od [MAX_FIRST_FLIGHT_STEPS] - hodnik pored stepeništa, nije se penjao.
                        else -> (treads(c) + c.straight >= MAX_FIRST_FLIGHT_STEPS).also { if (it) c.progress = 0.0 }
                    }
                }
                // Početak drugog kraka, a okret sa međupodesta se nastavlja na istu stranu: okret je proglašen završenim
                // prerano (teren 29.10.2026, NB I -> P: 139° posle 5 koraka, pa još 60° na prvim koracima kraka - tačka je
                // to uzela za podest sprata i izašla sa stepeništa). Smer kraka prati okret, tačka ide dalje niz krak. Samo do
                // [LANDING_TURN_MAX_DEG] ukupno - okret preko toga nije međupodest (12.10.2026, NTP II: 307° u krug, izlazak).
                if (c.part == ClimbPart.SECOND && c.progress <= LANDING_TURN_TAIL_PROGRESS && off * c.turned > 0 &&
                    abs(c.turned + off) <= LANDING_TURN_MAX_DEG
                ) {
                    c.turned += off
                    c.flightHeading = heading
                    // Krak tek sada počinje: koraci okreta se ne broje u "drugi krak bez promene sprata".
                    c.secondSteps = 1
                    c.progress = (c.progress + 1.0 / treads(c)).coerceAtMost(1.0)
                    return false
                }
                // Okret pre kraja kraka (NB S, NTP S1-S3 - krak od 12-14 gazišta, tačka na kraku je ispred korisnika): nije
                // međupodest, vratio se niz krak - nazad na dno kraka.
                if (c.part == ClimbPart.FIRST && c.changes == 0 && c.stair.key in FULL_FLIGHT_STAIRS && c.progress < FULL_FLIGHT_TURN_AT) {
                    c.progress = 0.0
                    return true
                }
                // Početak okreta: posle prvog kraka međupodest; posle drugog podest sprata ka sledećem kraku (ako se
                // okreće na istu stranu kao na međupodestu i odredište nije na ovom spratu), inače silazi sa stepeništa.
                if (c.part == ClimbPart.SECOND) {
                    if (c.sense == 0 || (if (off > 0) 1 else -1) != c.sense || atDestinationFloor(c)) return true
                    c.part = ClimbPart.FLOOR_LANDING
                } else {
                    c.part = ClimbPart.LANDING
                }
                c.turned = off
                c.straight = 0
                labelDirection(c)
                c.progress = (abs(c.turned) / 180.0).coerceIn(0.0, 1.0)
                if (c.part == ClimbPart.LANDING && turnsAwayFromFlight(c) && gateBesideLanding(c) != null) c.progress = 0.0
                return false
            }
            ClimbPart.LANDING, ClimbPart.FLOOR_LANDING -> {
                c.turned += turn
                c.progress = (abs(c.turned) / 180.0).coerceIn(0.0, 1.0)
                if (c.part == ClimbPart.LANDING) {
                    labelDirection(c)
                    if (turnsAwayFromFlight(c) && gateBesideLanding(c) != null) c.progress = 0.0
                    turnedToGate(c, heading)?.let {
                        c.exitGate = it
                        c.part = ClimbPart.FIRST
                        c.progress = 0.0
                        return true
                    }
                }
                // Na podestu se okreće postepeno (NB 05.10.2026: 10-20° po koraku kroz ~10 koraka) - pravo je tek
                // korak skoro bez promene smera.
                if (abs(turn) > STRAIGHT_STEP_DEG) {
                    c.straight = 0
                    return false
                }
                c.straight++
                if (abs(c.turned) >= TURN_DONE_DEG) {
                    if (c.straight < TURN_SETTLED_STEPS) return false
                    // Okret završen: sledeći krak (posle podesta sprata - krak ka sledećem spratu).
                    if (c.part == ClimbPart.LANDING) {
                        c.part = ClimbPart.SECOND
                        c.secondSteps = 1
                    } else {
                        c.part = ClimbPart.FIRST
                        c.changedInLeg = false
                        if (c.fromPassage) c.restartWalk = true
                    }
                    c.flightHeading = heading
                    c.progress = 1.0 / treads(c)
                    c.straight = 0
                    return false
                }
                // Hoda pravo bez punog okreta: sa podesta sprata nastavio hodnikom; sa međupodesta u prolaz, ako ga ima (NB ->
                // Amfiteatri), inače nema kuda - nije se ni penjao (okret u hodniku pored stepeništa) -> nazad na dno kraka.
                val exitSteps = if (c.part == ClimbPart.LANDING) LANDING_EXIT_STEPS_BY_STAIR[c.stair.key] ?: LANDING_EXIT_STEPS
                else LANDING_EXIT_STEPS
                if (c.straight < exitSteps) return false
                if (c.part == ClimbPart.LANDING && c.up && stillOnFlight(c)) {
                    // "Okret" je bio klizanje kompasa na kraku - i dalje se penje prvim krakom.
                    c.extraTreads += c.straight
                    c.part = ClimbPart.FIRST
                    c.progress = 1.0
                    c.flightHeading = heading
                    c.turned = 0f
                    c.maxTurned = 0f
                    c.straight = 0
                    return false
                }
                if (c.part == ClimbPart.LANDING) {
                    val gate = if (c.up) c.stair.nodes[place.floor]?.let { landingGate(c.stair, it) } ?: landingGateBeside(c, heading)
                    else sideGateDown(c, heading)
                    if (gate == null && abs(c.turned) >= LANDING_ACROSS_TURN_DEG && c.straight < LANDING_ACROSS_STEPS) return false
                    if (gate == null && !c.up && turningToSideGate(c, heading)) return false
                    if (gate != null && !c.up) {
                        exitToSideGate(c, gate)
                        return true
                    }
                    c.exitGate = gate
                    c.part = ClimbPart.FIRST
                    c.progress = 0.0
                } else {
                    c.walkedPastFloorLanding = true
                }
                return true
            }
        }
    }

    /**
     * Silazak, prvi krak još nije počeo: tačka je ušla u stepenište (blizu vrha kraka), a koraci po ubrzanju još nisu
     * stepenice. Analiza 15.10.2026: replay je ulazio u stepenište medijana 7-8 koraka pre nego što ubrzanje pokaže silazak
     * (do 20) - ti koraci po podestu su brojani kao gazišta. Kad [GAIT_START_STEPS] od poslednja [GAIT_STEPS] koraka liče na
     * stepenice, krak počinje (i ti koraci se računaju kao gazišta - znak kasni). Bez znaka (džep, nema baze) ili posle
     * [DESCENT_HOLD_STEPS] koraka - kao ranije.
     */
    private fun holdsDescent(c: Climb): Boolean {
        if (c.up || c.part != ClimbPart.FIRST || c.changes > 0 || c.descentStarted) return false
        val recent = c.scores.toList()
        if (c.progress > 0.0 || recent.isEmpty() || recent.last() == null || ++c.heldSteps > DESCENT_HOLD_STEPS) {
            c.descentStarted = true
            return false
        }
        val stairLike = recent.count { it != null && it >= DESCENT_START_SCORE }
        if (stairLike < GAIT_START_STEPS) return true
        c.descentStarted = true
        // Ovaj korak doda još jedno gazište (dalji tok koraka).
        c.progress = (stairLike - 1).toDouble() / treads(c)
        return false
    }

    /**
     * Stigao prolazom na međupodest ([Climb.backGate]) i odmah se okrenuo nazad: [BACK_GATE_STEPS] koraka pravcem prolaza, pre nego što je krak
     * počeo - nazad na vrata prolaza. Replay 18.10.2026: iz AMF-a pasarelom do F-a pa nazad u AMF - tačka je sišla krakom u F.
     */
    private fun turnedBack(c: Climb, heading: Float): Boolean {
        val (inner, gate) = c.backGate ?: return false
        val a = local(inner.x, inner.y)
        val b = local(gate.x, gate.y)
        if (abs(angleDiffDeg(headingOnPlan(heading), azimuthOf(b.x - a.x, b.y - a.y))) > TURN_START_DEG) {
            c.backSteps = 0
            return false
        }
        if (++c.backSteps < BACK_GATE_STEPS) return false
        c.exitGate = inner to gate
        c.part = ClimbPart.FIRST
        c.progress = 0.0
        return true
    }

    /**
     * Iz prolaza na međupodest pa krakom naniže ([arriveOnLanding], [PASSAGE_HOLD_STAIRS]): koraci su po ubrzanju još ravan hod - tačka čeka
     * na međupodestu (najviše [DESCENT_HOLD_STEPS]). Teren 25.11.2026 (Kula -> trem -> AMF −1 -> Biblioteka): put do podesta 8 koraka
     * prekratak, pa je tačka prešla krak dok je korisnik hodao tremom i u hodniku −1 bila 12 m ispred (24.11. 8 m).
     */
    private fun holdsPassageDescent(c: Climb): Boolean {
        if (!c.fromPassage || c.up || c.part != ClimbPart.SECOND || c.descentStarted || c.stair.key !in PASSAGE_HOLD_STAIRS) return false
        val known = c.scores.lastOrNull() != null
        if (known && ++c.heldSteps <= DESCENT_HOLD_STEPS && (c.scores.size < GAIT_STEPS || gaitBelow(c, DESCENT_FLAT_SCORE))) return true
        c.descentStarted = true
        // Ovaj korak doda još jedno gazište (dalji tok koraka).
        if (known) c.progress = (GAIT_STEPS - 1).toDouble() / treads(c)
        return false
    }

    /**
     * Stepeništem [c] je upravo stigao na sprat odredišta (ista zgrada): okret posle kraka je izlazak sa stepeništa, ne podest sprata
     * ka sledećem kraku. Teren 03.11.2026 popodne (NTP I -> III, S2, odredište NTP-307): okret ka hodniku na III je bio na istu stranu
     * kao na međupodestu, pa je tačka 8 koraka išla podestom sprata ka kraku za IV i stajala na njegovom dnu - "Zaglavila se tačka pri
     * izlasku iz S2", "Ovde sam" 11,3 m.
     */
    private fun atDestinationFloor(c: Climb): Boolean =
        c.changes > 0 && destination?.let { it.buildingId == c.stair.buildingId && it.floor == place.floor } == true

    /** Poslednja [GAIT_STEPS] koraka imaju znak stepenica, a medijana je ispod [limit]. */
    private fun gaitBelow(c: Climb, limit: Float): Boolean = gaitMedian(c)?.let { it < limit } == true

    private fun gaitAtLeast(c: Climb, limit: Float): Boolean = gaitMedian(c)?.let { it >= limit } == true

    private fun gaitMedian(c: Climb): Float? {
        if (c.scores.size < GAIT_STEPS || c.scores.any { it == null }) return null
        return c.scores.map { it!! }.sorted()[GAIT_STEPS / 2]
    }

    /**
     * Gazišta kraka kojim tačka sada ide: po stepeništu i kraku ([FLIGHT_TREADS_BY_STAIR]), inače po zgradi, inače
     * [FLIGHT_TREADS]. "Donji" krak je deo putanje od dna kraka naviše do međupodesta (sa sprata naviše), "gornji" od
     * međupodesta do sprata iznad.
     */
    private fun treads(c: Climb): Int {
        val lower = c.up == (c.part == ClimbPart.FIRST)
        return FLIGHT_TREADS_BY_STAIR[c.stair.key]?.invoke(place.floor, lower)
            ?: FLIGHT_TREADS_BY_BUILDING[c.stair.buildingId] ?: FLIGHT_TREADS
    }

    /**
     * Prvi korak sa dna kraka ide na krak: do [NOT_ON_FLIGHT_DEG] od smera kraka i bliže smeru kraka nego smeru ka hodniku.
     * Teren 09.10.2026 uveče, NTP III: "Ovde sam" pored S1, pa hod ka hodniku ~90° od kraka (kompas +7°) - prag od 100° je
     * to pustio na krak, tačka je išla stepenicama, korisnik je dvaput ponovo pokrenuo praćenje.
     */
    private fun onFlight(c: Climb, heading: Float): Boolean {
        val onPlan = headingOnPlan(heading)
        val toFlight = abs(angleDiffDeg(onPlan, flightPlanDeg(c)))
        if (toFlight > NOT_ON_FLIGHT_DEG) return false
        val foot = (if (c.up) c.stair.nodes[place.floor] else c.stair.downNodes[place.floor]) ?: return true
        val a = local(foot.x, foot.y)
        val b = c.stair.corridor(foot).let { local(it.x, it.y) }
        if (distance(a, b) < 0.1) return true
        return toFlight <= abs(angleDiffDeg(onPlan, azimuthOf(b.x - a.x, b.y - a.y)))
    }

    /** Smer prvog kraka na planu (0 = gore, u smeru kazaljke): naviše od dna kraka naviše, naniže od dna kraka naniže. */
    private fun flightPlanDeg(c: Climb): Float {
        val (a, b) = firstFlight(c) ?: return 0f
        return azimuthOf(b.x - a.x, b.y - a.y)
    }

    /**
     * Posle dodira na međupodestu ([TAP_LANDING_T]): koraci [check] (odstupanje od prvog kraka sa znakom) se okreću na stranu
     * međupodesta i stigli su do pravca drugog kraka -> true; okret još traje (do [TAP_LANDING_CHECK_STEPS]) -> null; inače false.
     */
    private fun turnToSecondFlight(c: Climb, check: List<Pair<Float, Float?>>): Boolean? {
        if (c.tapProgress < TAP_LANDING_T) return false
        val path = pathOf(c)?.takeIf { it.size == 4 && !isStraight(it) } ?: return false
        val p = (if (c.up) path else path.reversed()).map { local(it.x, it.y) }
        val first = azimuthOf(p[1].x - p[0].x, p[1].y - p[0].y)
        val second = azimuthOf(p[3].x - p[2].x, p[3].y - p[2].y)
        val side = angleDiffDeg(azimuthOf(p[2].x - p[1].x, p[2].y - p[1].y), first).let { if (it > 0f) 1f else if (it < 0f) -1f else return false }
        if (check.any { it.first * side < -TAP_CHECK_DEG }) return false
        if (abs(angleDiffDeg(first + check.last().first, second)) <= TAP_CHECK_DEG) return true
        return if (check.size < TAP_LANDING_CHECK_STEPS) null else false
    }

    /**
     * Potvrda posle dodira na međupodestu sa okrenutim prvim korakom ([Climb.tapLanding]): okret do pravca drugog kraka
     * ([turnToSecondFlight]) i znak ubrzanja - silazak drugim krakom ima znak silaska ([byGait]), penjanje ga nema (nazad niz
     * prvi krak bi ga imalo). Prvi koraci posle stajanja imaju slab znak (01.12.2026: −1,29, 0,13, −0,60, 0,71, 0,87), pa se
     * čeka do [TAP_LANDING_CHECK_STEPS] koraka. Bez znaka (džep, nema baze) - samo okret. null = još se čeka.
     */
    private fun tapLandingConfirmed(c: Climb, check: List<Pair<Float, Float?>>, byGait: Boolean): Boolean? {
        val turned = turnToSecondFlight(c, check) ?: return null
        if (!turned) return false
        val known = check.mapNotNull { it.second }
        val gaitOk = when {
            known.size < GAIT_STEPS -> true
            c.up -> known.count { it >= DESCENT_START_SCORE } < GAIT_START_STEPS
            else -> byGait
        }
        return if (gaitOk) true else if (check.size < TAP_LANDING_CHECK_STEPS) null else false
    }

    /** Prvi krak hoda [c] u metrima plana: (dno, vrh) - naviše od dna kraka naviše, naniže od dna kraka naniže. */
    private fun firstFlight(c: Climb): Pair<PointM, PointM>? {
        val path = pathOf(c) ?: return null
        val (a, b) = if (c.up) path[0] to path[1] else path[3] to path[2]
        return local(a.x, a.y) to local(b.x, b.y)
    }

    /**
     * Prolaz sa podesta na kraju prvog kraka, pravo ispred (AMF S1: trem ka Kuli ispod krakova): do 0,5 m iza kraja
     * kraka i najviše 3,5 m u stranu. NB prolaz ka AMF-u je sa strane međupodesta - do njega se skreće ([landingGate]).
     */
    private fun gateAhead(c: Climb): Pair<Node, Node>? {
        val start = (if (c.up) c.stair.nodes[place.floor] else c.stair.downNodes[place.floor]) ?: return null
        // Prolaz sa kraka naniže (NB I -> stakleni prolaz) tek posle [FLIGHT_PASSAGE_STEPS] koraka pravo, i to ravnih po znaku
        // ubrzanja. Replay 19.10.2026 (1298 s, telefon u džepu - znaka nema): krak je trajao 17 koraka (računa se 11), pa je
        // 6 koraka "pravo posle kraja" bio još krak - lažan izlazak u prolaz, promašaj 20 m.
        // Bez znaka (nema baze - snimak je počeo na stepeništu, džep) prolaz važi kad je odredište u zgradi u koju vodi. Teren 12.11.2026
        // (205 -> A1, praćenje uključeno na II spratu pored stepeništa): znaka nije bilo, pa je tačka 50 s stajala na međupodestu dok je
        // korisnik prošao prolaz i sišao do A1 ("Tačka nije skrenula u prolaz").
        // Odredište u toj zgradi je dovoljno i uz znak. Teren 13.11.2026 (205 -> A1): znak je postojao (ravan hod pre stepenica), a
        // medijana u prolazu je bila 0,4-0,7 (na kraju prolaza su stepenice naniže ka A1) - tačka je stajala na međupodestu, pa
        // vraćena na vrh kraka ("Tačka nikako nije mogla da uđe u prolaz").
        val gate = landingGate(c.stair, start)
            ?: landingGate(c.stair, start, viaFlight = true)
                ?.takeIf {
                    !c.up && c.straight >= FLIGHT_PASSAGE_STEPS &&
                        (gaitBelow(c, DESCENT_FLAT_SCORE) || leadsToDestination(it.second))
                }
            ?: return null
        val (a, b) = firstFlight(c) ?: return null
        val length = distance(a, b).takeIf { it > 0 } ?: return null
        val ux = (b.x - a.x) / length
        val uy = (b.y - a.y) / length
        val g = local(gate.second.x, gate.second.y)
        val ahead = (g.x - b.x) * ux + (g.y - b.y) * uy
        val aside = abs((g.x - b.x) * uy - (g.y - b.y) * ux)
        return gate.takeIf { ahead >= -0.5 && aside <= 3.5 }
    }

    /**
     * Penjanje, kraj prvog kraka po broju gazišta, a pravo ispred je prolaz ([gateAhead]) koji ne vodi u zgradu odredišta: koraci po
     * ubrzanju i dalje liče na stepenice ([CLIMB_STAIR_SCORE], najviše [CLIMB_EXTRA_TREADS] koraka) - tačka čeka na međupodestu umesto da
     * izađe u prolaz. Teren 24.11.2026 (Biblioteka -> F 006, AMF S1 −1 -> P): tačka je na krak ušla ~5 koraka pre korisnika, a kompas je na
     * kraku klizio 45° - to je bio "okret na međupodestu", pa posle 4 koraka pravo izlazak u prolaz ka Kuli dok se korisnik još penjao
     * (znak 0,3-0,8): pravi okret i drugi krak nisu prepoznati, ostala je na −1 ("Ovde sam" na P tek ručno).
     * Isto silazak ([DESCENT_STAIR_SCORE], [DESCENT_EXTRA_TREADS]): teren 25.11.2026 (A2 -> Biblioteka, AMF S1 levim krakom): tačka je krak
     * završila 4 koraka pre korisnika (znak 0,7-1,1) i izašla u trem ka Kuli, pa se vratila na podest tek 10 s kasnije.
     */
    private fun stillOnFlight(c: Climb): Boolean {
        val extra = if (c.up) CLIMB_EXTRA_TREADS else DESCENT_EXTRA_TREADS
        if (c.part == ClimbPart.SECOND || c.changes > 0 || c.extraTreads >= extra) return false
        // Trem ka Kuli se i sam spušta (znak stepenica i u njemu): silazak samo kad je odredište ispod, u istoj zgradi.
        if (!c.up && !destinationBelow(c)) return false
        if (!gaitAtLeast(c, if (c.up) CLIMB_STAIR_SCORE else DESCENT_STAIR_SCORE)) return false
        val gate = gateAhead(c) ?: return false
        return !leadsToDestination(gate.second)
    }

    /** Odredište je ispod sprata na kome je tačka, u zgradi stepeništa [c]. */
    private fun destinationBelow(c: Climb): Boolean =
        destination?.let { it.buildingId == c.stair.buildingId && it.floor < place.floor } == true

    /** Prolaz [gate] ovog mesta vodi u drugu zgradu, a odredište je u njoj. */
    private fun leadsToDestination(gate: Node): Boolean {
        val dest = destination ?: return false
        if (dest.buildingId == place.buildingId) return false
        return gateways[place].orEmpty().any { it.node.id == gate.id && it.target.buildingId == dest.buildingId }
    }

    /**
     * Silazak, međupodest posle prvog kraka: prolaz sa strane međupodesta do koga vodi samo ivica za rutu ([Gateway.viaFlight];
     * F-blok: sa I sprata niz južni krak, pa desno na pasarelu ka Amfiteatrima) - ako korisnik posle okreta hoda ka njemu (do
     * [SIDE_GATE_DEG]). Inače null (NB: prolaz je pravo ispred kraka - [gateAhead]; okret na međupodestu je ka drugom kraku).
     *
     * Ne kad je odredište ispod, u istoj zgradi ([destinationBelow]) - prolaz sa međupodesta vodi u drugu zgradu. Teren 26.11.2026 (A2 ->
     * Biblioteka, AMF S1 levim bočnim krakom): okret ulevo na podestu ka srednjem kraku (157° -> 135° -> 116° -> 92°, 14-24° po koraku) je
     * prošao kroz pravac trema ka Kuli, pa je tačka izašla u trem, a srednji krak naniže (ka severu) uzela za desni bočni krak naviše
     * ("Otišla na bočni kad sam išao centralnim", ostala na P).
     */
    private fun sideGateDown(c: Climb, heading: Float): Pair<Node, Node>? {
        if (destinationBelow(c)) return null
        val foot = c.stair.downNodes[place.floor] ?: return null
        val gate = landingGate(c.stair, foot, viaFlight = true) ?: return null
        val path = pathOf(c) ?: return null
        val turn = local(path[2].x, path[2].y)
        val g = local(gate.second.x, gate.second.y)
        if (distance(turn, g) < 0.5) return null
        return gate.takeIf { abs(angleDiffDeg(headingOnPlan(heading), azimuthOf(g.x - turn.x, g.y - turn.y))) <= SIDE_GATE_DEG }
    }

    /**
     * Penjanje, međupodest: prolaz ovog sprata do [LANDING_BESIDE_GATE_M] od mesta okreta (kraj prvog kraka), ka kome hoda (do
     * [SIDE_GATE_DEG]) - u grafu nije na putu preko podesta ([landingGate]). F prizemlje: pasarela je vezana pravo za hodnik (replay
     * 04.10.2026 - ravnim hodom iz hodnika), a teren 08.11.2026 (F 010 -> Skriptarnica): krakom naviše na podest pa desno na pasarelu -
     * posle 8 koraka "pravo" tačka je vraćena na dno kraka i tamo stajala ("Zaglavila se tačka na stepeništu, podestu F-bloka").
     * Vraća (čvor pre prolaza, čvor prolaza) ili null.
     */
    private fun landingGateBeside(c: Climb, heading: Float): Pair<Node, Node>? {
        val path = pathOf(c) ?: return null
        val turn = local(path[1].x, path[1].y)
        val onPlan = headingOnPlan(heading)
        return gateways[place].orEmpty().filter { !it.viaFlight }.mapNotNull { gw ->
            val g = local(gw.node.x, gw.node.y)
            val d = distance(turn, g)
            if (d > LANDING_BESIDE_GATE_M || d < 0.3) return@mapNotNull null
            if (abs(angleDiffDeg(onPlan, azimuthOf(g.x - turn.x, g.y - turn.y))) > SIDE_GATE_DEG) return@mapNotNull null
            val inner = innerOf(gw.node) ?: return@mapNotNull null
            (inner to gw.node) to d
        }.minByOrNull { it.second }?.first
    }

    /** Penjanje, međupodest: okrenuo se na stranu suprotnu od drugog kraka (na crtežu krakova). */
    private fun turnsAwayFromFlight(c: Climb): Boolean {
        if (!c.up || c.changes > 0 || abs(c.turned) < TURN_START_DEG) return false
        val path = pathOf(c) ?: return false
        val a = local(path[1].x, path[1].y)
        val b = local(path[2].x, path[2].y)
        return c.turned * angleDiffDeg(azimuthOf(b.x - a.x, b.y - a.y), flightPlanDeg(c)) < 0
    }

    /**
     * Penjanje, međupodest: uzastopni koraci ([GATE_TURN_STEPS], [ACROSS_GATE_STEPS]) već idu u prolaz, pa se ne čeka [LANDING_EXIT_STEPS] koraka pravo:
     * - prolaz pored kraja kraka, na strani suprotnoj od drugog kraka (F prizemlje: drugi krak je levo, pasarela desno) - okret na tu
     *   stranu i hod ka njemu. Teren 23.11.2026 (F 006 -> A2): tačka je 4 koraka išla podestom na suprotnu stranu, pa skočila na vrata
     *   pasarele ("kao da je bilo malo kašnjenje na prelazu sa stepenica F-bloka u prolaz"); isto 17.11.
     * - prolaz u zgradu odredišta do koga se ide popreko preko međupodesta, a prolaz je istim pravcem kao krak (NB -> stakleni prolaz):
     *   okret ka podestu, pa nazad na pravac kraka (drugi krak bi bio okret od ~180°). Teren 23.11.2026 (016 -> A1): tačka je čekala na
     *   međupodestu do "Ovde sam" na vratima prolaza ("Preko podesta kod stepenica NB").
     */
    private fun turnedToGate(c: Climb, heading: Float): Pair<Node, Node>? {
        if (!c.up || c.changes > 0) return null
        c.maxTurned = maxOf(c.maxTurned, abs(c.turned))
        val beside = if (turnsAwayFromFlight(c)) landingGateBeside(c, heading) else null
        val gate = beside ?: acrossGate(c, heading)
        c.gateTurnSteps = if (gate == null) 0 else c.gateTurnSteps + 1
        return gate?.takeIf { c.gateTurnSteps >= if (beside != null) GATE_TURN_STEPS else ACROSS_GATE_STEPS }
    }

    /** Vidi [turnedToGate]: prolaz u zgradu odredišta istim pravcem kao krak, posle okreta ka podestu i nazad. */
    private fun acrossGate(c: Climb, heading: Float): Pair<Node, Node>? {
        if (c.maxTurned < TURN_START_DEG || abs(c.turned) > GATE_BACK_DEG) return null
        val foot = c.stair.nodes[place.floor] ?: return null
        val gate = landingGate(c.stair, foot)?.takeIf { leadsToDestination(it.second) } ?: return null
        val a = local(gate.first.x, gate.first.y)
        val b = local(gate.second.x, gate.second.y)
        return gate.takeIf { abs(angleDiffDeg(headingOnPlan(heading), azimuthOf(b.x - a.x, b.y - a.y))) <= SIDE_GATE_DEG }
    }

    /** Čvor sprata uz kapiju [gate] (ne ivicom samo za rutu - [BuildingGraph.routeOnly], F prizemlje: krak do pasarele). */
    private fun innerOf(gate: Node): Node? = graph.neighbors(gate.id).map { it.first }.firstOrNull {
        it.buildingId == gate.buildingId && it.floor == gate.floor && graph.edge(gate.id, it.id)?.let(graph::routeOnly) != true
    }

    /**
     * Silazak, međupodest sa prolazom sa strane ([sideGateDown]; bar [SIDE_GATE_MIN_DEG] od pravca kraka): korisnik se još
     * okreće ka njemu - smer je između kraka i prolaza (do [SIDE_GATE_WAIT_DEG] od prolaza, na njegovu stranu), a čeka se
     * najviše [SIDE_GATE_WAIT_STEPS] koraka posle [LANDING_EXIT_STEPS]. Teren 02.11.2026 (F 214 -> Amfiteatri): niz krak sa
     * I sprata, pa okret ka pasareli postepeno, ~6° po koraku (115, 121, 127, 131, 138, 148, 163°; pasarela 180°) - posle 4
     * koraka "pravo" smer je bio 59° od pasarele, pa je tačka vraćena u hol I sprata ("Ovde sam" u Amfiteatrima).
     */
    private fun turningToSideGate(c: Climb, heading: Float): Boolean {
        if (c.straight >= LANDING_EXIT_STEPS + SIDE_GATE_WAIT_STEPS) return false
        val toGate = sideGate(c) ?: return false
        val flight = flightPlanDeg(c)
        val side = angleDiffDeg(toGate, flight)
        val onPlan = headingOnPlan(heading)
        val turned = angleDiffDeg(onPlan, flight)
        return turned * side > 0 && abs(angleDiffDeg(onPlan, toGate)) <= SIDE_GATE_WAIT_DEG
    }

    /**
     * Pravac (na planu) od kraja prvog kraka naniže do prolaza sa strane međupodesta ([sideGateDown]), ako je prolaz bar
     * [SIDE_GATE_MIN_DEG] od pravca kraka (F-blok: pasarela 90° desno); prolaz pravo ispred kraka (NB) je [gateAhead] - null.
     */
    private fun sideGate(c: Climb): Float? {
        if (c.up) return null
        val foot = c.stair.downNodes[place.floor] ?: return null
        val gate = landingGate(c.stair, foot, viaFlight = true) ?: return null
        val path = pathOf(c) ?: return null
        val turn = local(path[2].x, path[2].y)
        val g = local(gate.second.x, gate.second.y)
        if (distance(turn, g) < 0.5) return null
        val toGate = azimuthOf(g.x - turn.x, g.y - turn.y)
        return toGate.takeIf { abs(angleDiffDeg(it, flightPlanDeg(c))) >= SIDE_GATE_MIN_DEG }
    }

    /** Silazak na vrata prolaza sa strane međupodesta: okret nazad je nastavak silaska ([turnAtGate]), korak napred ulazi u njega. */
    private fun exitToSideGate(c: Climb, gate: Pair<Node, Node>) {
        c.exitGate = gate
        c.exitAhead = true
        c.gateTurned = 0f
        c.gateSteps = 0
        c.gateFrom = pathOf(c)?.get(2)?.let { Offset(it.x, it.y) }
        c.part = ClimbPart.FIRST
        c.progress = 0.0
    }

    /**
     * Na međupodestu, pre promene sprata: strana okreta po crtežu krakova kaže kojim krakom je išao (penjanje se okreće
     * na stranu [pathUpTurns]) - ako je ušao na drugi krak nego što se mislilo, tačka prelazi na njega. Stepenište sa dva
     * nivoa (AMF S1): smer je poznat (sa najnižeg gore, sa najvišeg dole), a strana okreta bira bočni krak.
     */
    private fun labelDirection(c: Climb) {
        if (c.changes > 0 || abs(c.turned) < TURN_START_DEG) return
        val turn = if (c.turned > 0) 1 else -1
        val canUp = (place.floor + 1) in c.stair.nodes
        val canDown = (place.floor - 1) in c.stair.nodes
        c.up = if (canUp && canDown) pathUpTurns[c.stair.key]?.let { turn == it } ?: c.up else canUp
        selectVariant(c, if (c.up) turn else -turn)
    }

    /**
     * Okret od [STAIR_TURN_DEG] na jednu stranu (pa svakih sledećih [STAIR_TURN_PER_FLOOR_DEG]) -> sprat više ili niže,
     * po strani okreta. Vraća [PlaceReason.STEPENICE] ako je sprat promenjen.
     */
    private fun changeFloorOnStairs(climb: Climb): PlaceReason? {
        val sense = climb.walk.floorTurn(climb.changes, climb.sense, onStair = true).takeIf { it != 0 } ?: return null
        val stair = climb.stair
        // Prva promena i na samom stepeništu traži letove pravcem krakova (kao pored njega, [stairTurnNearby]). Teren
        // 12.10.2026 (posle zabrane grane lifta tačka iz hola NB I sprata stiže do stepeništa): hod hodnikom pa petlja od
        // ~280° po holu, pa korak ka kraku - "let" pre okreta je bio popreko na krakove (81°). Na stepeništu je prag širi:
        // 03.10.2026 NB P -> I kompas u stepeništu ~55° pored kraka (drugi let 122° umesto 180°), a to je pravi prelaz.
        // Silazak po znaku ubrzanja ([STAIR_ENTER_GAIT_DEG]): kompas u stepeništu NB-a je 02.11.2026 drugi krak I -> P video 85°
        // pored ose (prvi 60°) - promena sprata je izostala ("drugi krak bez promene sprata").
        val gaitDown = !climb.up && gaitDescends(climb.scores)
        if (climb.changes == 0 && !gaitDown && !flightsAlongStair(stair, climb.walk, ON_STAIR_FLIGHT_AXIS_DEG)) return null
        val from = place.floor
        val up = (from + 1) in stair.nodes
        val down = (from - 1) in stair.nodes
        val known = pathUpTurns[stair.key] ?: learnedUpTurns[stair.key] ?: STAIR_UP_TURN[stair.key]
        val hint = destination?.takeIf { it.buildingId == stair.buildingId && it.floor != from }?.floor
        // Sa najnižeg/najvišeg nivoa smer je poznat - i uči se strana okreta (ako se već ne zna; stepeništa sa dva nivoa
        // ne treba učiti).
        val learn = stair.nodes.size > 2 && known == null
        val step = when {
            up && !down -> 1.also { if (learn) learnedUpTurns[stair.key] = sense }
            down && !up -> (-1).also { if (learn) learnedUpTurns[stair.key] = -sense }
            !up -> return null
            known != null -> if (known == sense) 1 else -1
            hint != null -> if (hint > from) 1 else -1
            else -> 1
        }
        climb.walk.confirmChange()
        climb.sense = sense
        climb.changes++
        // Na novom spratu hod se meri od čvora stepeništa: drugi let se vraća ka podestu sprata, pa bi stari hod
        // (do 3 m) mogao odmah da izgleda kao izlazak u hodnik.
        climb.offsetX = 0.0
        climb.offsetY = 0.0
        // Sa krakovima: tačka na drugom kraku (već sprat iznad/ispod), koliko je koraka njime prešao.
        climb.up = step > 0
        selectVariant(climb, if (climb.up) sense else -sense)
        climb.part = ClimbPart.SECOND
        climb.changedInLeg = true
        climb.secondSteps = climb.walk.currentRunSteps()
        climb.flightHeading = climb.lastHeading
        climb.straight = 0
        place = PdrPlace(place.buildingId, from + step)
        // Posle promene sprata - broj gazišta zavisi od kraka na novom spratu (NTP S1: prvi krak iz prizemlja 13).
        climb.progress = (climb.secondSteps.toDouble() / treads(climb)).coerceAtMost(1.0)
        lastStairChange = StairChange(stair.key, stair.buildingId, from, from + step, sense, guessed = up && down && known == null)
        stepsSinceStairChange = 0
        return PlaceReason.STEPENICE
    }

    /** Hod na stepeništu (od čvora) u pravcu hodnika, u metrima. */
    private fun towardCorridorM(climb: Climb): Double {
        val s = climb.stair.nodes.getValue(place.floor)
        val c = climb.stair.corridors.getValue(place.floor)
        val a = local(s.x, s.y)
        val b = local(c.x, c.y)
        val length = distance(a, b).takeIf { it > 0 } ?: return 0.0
        return (climb.offsetX * (b.x - a.x) + climb.offsetY * (b.y - a.y)) / length
    }

    /**
     * Pozicija na stepeništu. Sa krakovima: tačka na putanji (penjanje od dna kraka naviše, silazak od dna kraka naniže),
     * bez lepljenja na graf. Bez krakova: na ivici stepenište - hodnik, koliko je hodao ka hodniku; slobodna = čvor + hod.
     */
    private fun showClimb(climb: Climb) {
        val path = pathOf(climb)
        if (path != null) {
            val ordered = if (climb.up) path else path.asReversed()
            if (isStraight(path)) {
                val scale = graph.placement(place.buildingId).scale
                raw = pointAlong(ordered, climb.progress, scale.widthM.toDouble(), scale.heightM.toDouble())
                match = null
                return
            }
            // Drugi krak je gotov, a hoda dalje: dok se izlazak ne potvrdi ([EXIT_OVERFLOW_STEPS]), tačka već ide ka hodniku -
            // tamo je i stavlja izlazak. Teren 13.10.2026, NB II -> III: "malo je zakasnelo prešao sa stepenica na ravni deo,
            // nekih 3 koraka kasnije" - tačka je stajala na vrhu kraka.
            afterFlight(climb)?.let {
                raw = it
                match = null
                return
            }
            val (a, b, c, d) = ordered
            val (from, to) = when (climb.part) {
                ClimbPart.FIRST -> a to b
                ClimbPart.LANDING -> b to c
                ClimbPart.SECOND -> c to d
                ClimbPart.FLOOR_LANDING -> d to a
            }
            val t = climb.progress.toFloat()
            raw = Offset(from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t)
            match = null
            return
        }
        val s = climb.stair.nodes.getValue(place.floor)
        val c = climb.stair.corridors.getValue(place.floor)
        val length = distance(local(s.x, s.y), local(c.x, c.y))
        val t = if (length > 0) (towardCorridorM(climb) / length).coerceIn(0.0, 1.0) else 0.0
        val scale = graph.placement(place.buildingId).scale
        val free = Offset(
            (s.x + climb.offsetX / scale.widthM).toFloat().coerceIn(0f, 1f),
            (s.y + climb.offsetY / scale.heightM).toFloat().coerceIn(0f, 1f),
        )
        raw = free
        match = MatchedPosition(EdgePoint(s, c, t), free.x, free.y)
    }

    /** Sa stepeništa u hodnik: od tačke na stepeništu (kraj kraka / ivica stepenište - hodnik) dalje map-matching sprata. */
    private fun leaveStairs(climb: Climb) {
        trace?.invoke(String.format(Locale.ROOT, "stepenište %s: izlaz (%s, krak %.2f, promena %d)", climb.stair.key, climb.part, climb.progress, climb.changes))
        this.climb = null
        stepStarts.clear()
        stepsSinceStairExit = 0
        // Bez promene sprata koraci ostaju za sledeći ulazak (let pre okreta); posle promene ne - isti okret bi se brojao
        // još jednom.
        if (climb.changes == 0) watch = climb.walk.detached()
        // Sa podesta sprata je otišao pravo, pored dna sledećeg kraka - ne ulazi odmah na njega. Teren 13.10.2026, NTP II (i
        // 12.10. uveče): silazak III -> II, pa ~8 koraka pored S1-D ka hodniku i istočno ka L1 - pravac sledećeg kraka naniže,
        // pa je tačka posle 3 koraka opet ušla na krak ("nije otišao na L1, nego je krenuo na stepenice").
        // Isto i kad je stigao na sprat odredišta ([atDestinationFloor]): NTP S2 na III 03.11.2026 popodne - posle izlaska je hod ka
        // glavnom hodniku (dno kraka naviše i naniže su vezani koso za isti čvor hodnika) posle 2 koraka opet ušao na krak ka IV.
        if (climb.walkedPastFloorLanding || atDestinationFloor(climb)) offFlightStair = climb.stair.key to place.floor
        climb.exitGate?.let { (inner, gate) ->
            // Na kraju puta preko međupodesta, na vratima prolaza - sledeći koraci napolje prelaze prolaz.
            raw = Offset(gate.x, gate.y)
            match = MatchedPosition(EdgePoint(inner, gate, 1.0), gate.x, gate.y)
            if (climb.exitAhead) landingClimb = climb
            return
        }
        showClimb(climb)
        val point = afterFlight(climb) ?: match?.point?.let { Offset(it.x, it.y) } ?: raw!!
        raw = point
        match = matcherFor(place)?.start(point.x, point.y)
    }

    /**
     * Silazi posle drugog kraka (hodao je pravo dalje - podest sprata, hodnik): tačka na ivici dno kraka - hodnik, koliko je
     * tim koracima prešao, a ne na dnu kraka. Analiza promašaja 12.10.2026, NTP II 08.10.: tačka je ostala na čvoru S2, korisnik
     * je skrenuo hodnikom ka liftovima (korak popreko na ivicu do hodnika - bez napretka), pa je posle 3 koraka opet ušla na
     * krak i tu ostala (25 m promašaja). null: nije taj slučaj.
     */
    private fun afterFlight(climb: Climb): Offset? {
        // Penjanje bočnim krakom AMF S1 izlazi na račvanje S1-D, ne na vrh kraka: put trakom od vrha kraka (8 m u grafu) je
        // proban 20.10.2026 uveče i bio je gori - 19.10. i 20.10. je korisnik od vrha kraka do oznake u hodniku prešao 4-5 m
        // manje nego što graf trakom kaže (promašaj 1,4 -> 3,7 m i 2,4 -> 5,5 m).
        if (climb.part != ClimbPart.SECOND || climb.progress < 1.0 || climb.straight <= 0 || pathOf(climb) == null) return null
        val foot = (if (climb.up) climb.stair.downNodes[place.floor] else climb.stair.nodes[place.floor]) ?: return null
        val corridor = climb.stair.corridor(foot)
        val length = distance(local(foot.x, foot.y), local(corridor.x, corridor.y)).takeIf { it > 0 } ?: return null
        val t = (climb.straight * walkStepM / length).coerceIn(0.0, 1.0).toFloat()
        return Offset(foot.x + (corridor.x - foot.x) * t, foot.y + (corridor.y - foot.y) * t)
    }

    /**
     * Prolaz sa međupodesta stepeništa [stair] na trenutnom spratu (NB prizemlje -> Amfiteatri): od dna kraka naviše
     * putem koji ne ide u hodnik do čvora prolaza. Vraća (čvor pre prolaza, čvor prolaza).
     */
    private fun landingGate(stair: Stair, foot: Node, viaFlight: Boolean = false): Pair<Node, Node>? {
        val gates = gateways[place].orEmpty().filter { viaFlight || !it.viaFlight }.map { it.node.id }.toSet()
        // Put preko podesta ide hodnikom (ne kroz vrata i sale): AMF S1 od 16.10.2026 ima traku do kraka i vrata Čitaonice uz nju.
        // Ni preko dna drugog kraka (NB od 30.10.2026: dna oba kraka su spojena podestom sprata).
        fun onWay(n: Node) = n.floor == foot.floor && n.buildingId == foot.buildingId && n.type != NodeType.VRATA &&
            n.type != NodeType.PROSTORIJA && n.type != NodeType.STEPENISTE
        var prev = foot
        var current = graph.neighbors(foot.id).map { it.first }
            .firstOrNull { onWay(it) && it.id != stair.corridor(foot).id } ?: return null
        repeat(LANDING_GATE_HOPS) {
            if (current.id in gates) return prev to current
            val next = graph.neighbors(current.id).map { it.first }
                .firstOrNull { it.id != prev.id && onWay(it) } ?: return null
            prev = current
            current = next
        }
        return null
    }

    /**
     * Ručno označavanje ubrzo posle promene sprata na stepeništu: na koju stranu je stvarno išao (gore ili dole od
     * sprata sa koga je krenuo) -> strana okreta pri penjanju za to stepenište.
     */
    private fun learnStairTurn(place: PdrPlace) {
        val change = lastStairChange ?: return
        lastStairChange = null
        if (stepsSinceStairChange > STAIR_LEARN_STEPS || place.buildingId != change.buildingId) return
        if ((stairs[change.stairKey]?.nodes?.size ?: 0) <= 2 || change.stairKey in pathUpTurns) return
        val actual = place.floor.compareTo(change.fromFloor)
        if (actual != 0) learnedUpTurns[change.stairKey] = if (actual > 0) change.turn else -change.turn
    }

    /** Napolju: tačka duboko u obrisu zgrade sa planom, blizu njenog ulaza -> u zgradu, na taj ulaz. */
    /**
     * Napolju posle koraka ([stepM]: dužina koraka, uz ponovljene): tačka u obrisu zgrade sa planom blizu njenog ulaza ->
     * ulazak, ali tek kad koraci pređu put koji je tačka tada imala do ulaza ([PendingEntry]). Pređeni put je zbir dužina
     * koraka, ne deo u pravcu ulaza: tačka koja uđe u obris pravo kroz vrata je već iza njih, a tačka koju GPS drži bočno
     * od vrata ide pored njih (teren 08.10.2026, NB: tačka 5 m bočno, korisnik ide popreko na zid ka vratima).
     */
    private fun enterBuilding(stepM: Double): PlaceReason? {
        val p = meters(PdrPlace.CAMPUS, raw ?: return null)
        rejectedEntrance?.let { if (distance(graph.position(it), p) > ENTER_RADIUS_M) rejectedEntrance = null }
        rejectedEntry?.let { (_, door) -> if (distance(graph.position(door), p) > REJECTED_DEEP_RADIUS_M) rejectedEntry = null }
        exitedEntrance?.let { if (distance(graph.position(it), p) > ENTER_CANCEL_M) exitedEntrance = null }
        enterFromDeepInside(p)?.let { return it }
        pendingEntry?.let { pending ->
            val inward = pending.entrance.inward
            val last = campusSteps.lastOrNull()
            pending.walkedM += if (pending.byDirection && inward != null && last != null) {
                stepM * maxOf(0.0, last.x * inward.x + last.y * inward.y)
            } else {
                stepM
            }
            val slack = if (pending.byDirection) 0.0 else ENTER_SLACK_M
            // Ne kroz vrata korakom ka spolja: teren 22.10.2026, glavni ulaz NTP-a - GPS i tačka su korisnika uz zid držali
            // ~3 m u obrisu, ulazak je čekao put do vrata, a korisnik je tada išao uz zid (pa i ka spolja); ušao je ~10 koraka
            // kasnije, okretom ka hodniku - posle lažnog ulaska tačka je izašla, pa ušla duboko u obrisu, ispred njega.
            val outward = inward != null && last != null && last.x * inward.x + last.y * inward.y < 0
            if (pending.walkedM >= pending.remainingM - slack && !outward) return enter(pending.entrance)
            if (distance(graph.position(pending.entrance.outside), p) <= ENTER_CANCEL_M) return null
            pendingEntry = null
        }
        // Dok je smer zamrznut, tačku vodi GPS, a on korisnika uz zid drži i nekoliko metara u obrisu (19.10.2026, istočni zid
        // NTP-a: lažno kroz PASAŽ i sa 4 m dubine) - ulazi se samo duboko u obrisu ([enterFromDeepInside]).
        for ((buildingId, list) in entrances) {
            val outline = campus.building(buildingId) ?: continue
            if (headingFrozen || !outline.contains(p) || outline.distanceToWallM(p) < ENTER_DEPTH_M) continue
            val entrance = list.filter { it.outside.id != rejectedEntrance?.id && it.outside.id != exitedEntrance?.id }
                .minByOrNull { distance(graph.position(it.outside), p) } ?: continue
            val toDoor = distance(graph.position(entrance.outside), p)
            if (toDoor > ENTER_RADIUS_M) continue
            trace?.invoke(String.format(Locale.ROOT, "ulaz u obrisu: %s, do vrata %.1f m", entrance.outside.id, toDoor))
            if (toDoor <= ENTER_SLACK_M) return enter(entrance)
            pendingEntry = PendingEntry(entrance, toDoor)
            return null
        }
        if (!headingFrozen) stepsThroughDoor(p)?.let { return enter(it) }
        // Tačka van obrisa (GPS je vuče uz zid), ali koraci idu kroz vrata ka unutra.
        if (campusSteps.size < ENTER_STEPS) return null
        for (entrance in entrances.values.flatten()) {
            if (entrance.outside.id == rejectedEntrance?.id) continue
            val inward = entrance.inward ?: continue
            val toDoor = distance(graph.position(entrance.outside), p)
            if (toDoor > ENTER_STEPS_NEAR_M) continue
            val minCos = cos(Math.toRadians(if (entrance.outside.id == exitedEntrance?.id) EXITED_ENTER_STEP_ANGLE_DEG else ENTER_STEP_ANGLE_DEG))
            if (campusSteps.any { it.x * inward.x + it.y * inward.y < minCos }) continue
            trace?.invoke(String.format(Locale.ROOT, "ulaz po pravcu koraka: %s, do vrata %.1f m", entrance.outside.id, toDoor))
            pendingEntry = PendingEntry(entrance, toDoor, byDirection = true)
            return null
        }
        return null
    }

    /**
     * Trag samo po koracima (bez GPS-a) poslednjih [SHADOW_STEPS] koraka, od mesta tačke pre njih: prošao je do
     * [ENTER_STEPS_NEAR_M] od vrata ulaza i završava se bar [ENTER_DEPTH_M] iza njih, u obrisu zgrade -> taj ulaz. Teren
     * 29.10.2026, NB (zadatak do 204): korisnik "pravo prema ulazu", koraci ka zapadu kroz glavni ulaz, a GPS uz istočnu fasadu
     * (tačnost ~3 m) je pokazivao hod 24 m ka severu i tačku držao 11 m od vrata - ulaska nije bilo do "Ovde sam". [p]: tačka.
     */
    private fun stepsThroughDoor(p: PointM): Entrance? {
        if (campusTrail.size <= SHADOW_STEPS) return null
        val trail = campusTrail.toList().takeLast(SHADOW_STEPS + 1)
        val shadow = trail.drop(1).runningFold(trail.first().at) { at, s -> PointM(at.x + s.dx, at.y + s.dy) }
        val end = shadow.last()
        for ((buildingId, list) in entrances) {
            val outline = campus.building(buildingId) ?: continue
            if (outline.contains(shadow.first()) || !outline.contains(end) || outline.distanceToWallM(end) < ENTER_DEPTH_M) continue
            for (entrance in list) {
                if (entrance.outside.id == rejectedEntrance?.id || entrance.outside.id == exitedEntrance?.id) continue
                val inward = entrance.inward ?: continue
                val door = graph.position(entrance.outside)
                if (distance(door, p) > SHADOW_POINT_NEAR_M || shadow.minOf { distance(it, door) } > ENTER_STEPS_NEAR_M) continue
                if ((end.x - door.x) * inward.x + (end.y - door.y) * inward.y < ENTER_DEPTH_M) continue
                trace?.invoke(String.format(Locale.ROOT, "ulaz po tragu koraka: %s, tačka %.1f m od vrata", entrance.outside.id, distance(door, p)))
                return entrance
            }
        }
        return null
    }

    /**
     * GPS je prošao kroz vrata ulaza: tačna lokacija (do [GPS_DOOR_ACCURACY_M]) bar [GPS_DOOR_DEPTH_M] iza vrata u pravcu ulaza
     * i najviše [GPS_DOOR_LATERAL_M] u stranu, a prethodna lokacija bliže vratima - ulaz se koristi i kad koraci promaše
     * vrata. Tačka mora biti do [GPS_DOOR_POINT_M] od vrata. Teren 31.10.2026, glavni ulaz FTN-a u NTP-u: koraci su kod vrata
     * išli ~50° pored stvarnog pravca (GPS ka zapadu kroz vrata, koraci ka severoistoku), tačka je prošla 2 m od vrata, a
     * ulazak je došao 8 s (replay) / 21 s (telefon) kasnije - korisnik: "kasno je ušla iako je na mapi kampusa tačka već
     * odavno bila unutra". GPS je tada bio 4,9 m iza vrata, 1,6 m u stranu, tačnost 5 m.
     */
    private fun gpsThroughDoor(fix: GpsFix): Entrance? {
        if (fix.accuracyM > GPS_DOOR_ACCURACY_M) return null
        doorFixes.addLast(fix)
        while (fix.elapsedNs - doorFixes.first().elapsedNs > GPS_DOOR_WINDOW_NS) doorFixes.removeFirst()
        if (doorFixes.size < 2) return null
        val previous = doorFixes.elementAt(doorFixes.size - 2)
        val p = meters(PdrPlace.CAMPUS, raw ?: return null)
        for (entrance in entrances.values.flatten()) {
            if (entrance.outside.id == rejectedEntrance?.id || entrance.outside.id == exitedEntrance?.id) continue
            if (entrance.inside.id in GPS_DOOR_EXCLUDED) continue
            val inward = entrance.inward ?: continue
            val door = graph.position(entrance.outside)
            if (distance(door, p) > GPS_DOOR_POINT_M) continue
            fun depth(q: PointM) = (q.x - door.x) * inward.x + (q.y - door.y) * inward.y
            val lateral = abs((fix.point.x - door.x) * inward.y - (fix.point.y - door.y) * inward.x)
            if (depth(fix.point) < GPS_DOOR_DEPTH_M || lateral > GPS_DOOR_LATERAL_M || depth(previous.point) >= depth(fix.point)) continue
            // GPS je i prešao liniju vrata: malo pre toga je bio na samim vratima. Replay 22.10.2026, isti ulaz: GPS je uz zid
            // prilazio vratima iznutra (dubina 17 -> 4,6 m) i stao 5 m iza njih, a korisnik je ušao 13 s kasnije.
            if (doorFixes.none { f ->
                    depth(f.point) <= GPS_DOOR_AT_M &&
                        abs((f.point.x - door.x) * inward.y - (f.point.y - door.y) * inward.x) <= GPS_DOOR_AT_LATERAL_M
                }
            ) continue
            if (campus.building(entrance.inside.buildingId)?.contains(fix.point) != true) continue
            trace?.invoke(String.format(Locale.ROOT, "ulaz po GPS-u kroz vrata: %s, GPS %.1f m iza vrata, %.1f m u stranu", entrance.outside.id,
                depth(fix.point), lateral))
            return entrance
        }
        return null
    }

    /** Tačka napolju nesumnjivo duboko u zgradi ([DEEP_INSIDE_M]) -> na najbliži hodnik sprata ulaza te zgrade. */
    private fun enterFromDeepInside(p: PointM): PlaceReason? {
        // Dok je smer zamrznut, koraci idu pravcem GPS-a i nose tačku dalje od same lokacije - duboko mora biti i GPS. Teren
        // 27.10.2026, NTP: korisnik spolja uz istočni zid (telefon u džepu, oba senzora smera ćute), GPS 11-12 m u obrisu, a
        // tačka 14-15 m -> lažan ulazak kroz PASAŽ, pa izlazak na drugom kraju i GPS skok do glavnog ulaza.
        val fix = lastFusedFix
        if (headingFrozen && fix == null) return null
        val (buildingId, list) = entrances.entries.firstOrNull { (id, _) ->
            campus.building(id)?.let { b ->
                val deep = if (rejectedEntry?.first == id) deepInsideM(b) else DEEP_INSIDE_M
                b.contains(p) && b.distanceToWallM(p) >= deep &&
                    (!headingFrozen || b.contains(fix!!.point) && b.distanceToWallM(fix.point) >= deep)
            } == true
        } ?: run {
            deepSteps = 0
            return null
        }
        if (++deepSteps < DEEP_STEPS) return null
        deepSteps = 0
        rejectedEntry = null
        val trail = campusTrail.toList()
        val via = list.mapNotNull { entrance -> entryAlongTrail(entrance, trail, p) }.minByOrNull { it.second }
        if (via != null) {
            val (entrance, _, after) = via
            moveTo(entrance.inside)
            for (s in after) walkIndoor(s.azimuthDeg, s.lengthM)
            return PlaceReason.ULAZ
        }
        val floor = list.minOf { it.inside.floor }
        val place = PdrPlace(buildingId, floor)
        setAnchor(place, relative(place, p))
        // Na hodnik, ne na granu sale (matcher sa hodnika u salu ne ide - tačka bi ostala u sali).
        match = matcherFor(place)?.start(raw!!.x, raw!!.y, corridorOnly = true)
        varianceM2 = KNOWN_VARIANCE_M2
        stepsSinceChange = 0
        return PlaceReason.ULAZ
    }

    /**
     * Trag koraka napolju [trail] je prošao ulazu [entrance] najbliže do [DEEP_ENTRY_NEAR_M], a hod od tog mesta do [p]
     * ide ka unutra -> (ulaz, najmanje rastojanje, koraci posle tog mesta). Inače null.
     */
    private fun entryAlongTrail(entrance: Entrance, trail: List<TrailStep>, p: PointM): Triple<Entrance, Double, List<TrailStep>>? {
        if (trail.isEmpty()) return null
        val inward = entrance.inward ?: return null
        val door = graph.position(entrance.outside)
        val i = trail.indices.minBy { distance(trail[it].at, door) }
        val nearest = distance(trail[i].at, door)
        if (nearest > DEEP_ENTRY_NEAR_M) return null
        val net = PointM(p.x - trail[i].at.x, p.y - trail[i].at.y)
        val netM = hypot(net.x, net.y)
        if (netM < 1.0 || (net.x * inward.x + net.y * inward.y) / netM < cos(Math.toRadians(DEEP_ENTRY_INWARD_DEG))) return null
        return Triple(entrance, nearest, trail.drop(i + 1))
    }

    /** Korak u zgradi samo kroz map-matching (bez prelaza i stepeništa) - za korake posle ulaska koji su već napravljeni. */
    private fun walkIndoor(azimuthDeg: Float, lengthM: Float) {
        val scale = graph.placement(place.buildingId).scale
        val (dxM, dyM) = stepVector(place, azimuthDeg, lengthM)
        val raw = raw ?: return
        this.raw = Offset(
            (raw.x + dxM / scale.widthM).toFloat().coerceIn(0f, 1f),
            (raw.y + dyM / scale.heightM).toFloat().coerceIn(0f, 1f),
        )
        val matcher = matcherFor(place)
        match = matcher?.let { m -> match?.let { m.step(it, dxM, dyM) } ?: m.start(this.raw!!.x, this.raw!!.y) }
        walkedX += dxM
        walkedY += dyM
    }

    private fun enter(entrance: Entrance): PlaceReason {
        rejectedEntry = null
        moveTo(entrance.inside)
        anchorDistorted = entrance.inside.id in NO_BIAS_ENTRANCES
        entryCheck = EntryCheck(entrance)
        return PlaceReason.ULAZ
    }

    /**
     * Posle ulaska: korisnik koji stvarno uđe odmiče se od ulaza po grafu. Ako je posle [ENTRY_CHECK_MIN_M] pomeraja tačka
     * na grafu i dalje kod ulaza, a koraci ga vode uz zid ili napolje (ne duboko u obris) - ulazak je bio prerani: nazad
     * na kampus, na ulaz + pomeraj koraka.
     */
    private fun checkEntry(check: EntryCheck, azimuthDeg: Float, lengthM: Float, redo: Int): PlaceReason? {
        val (sx, sy) = stepVector(PdrPlace.CAMPUS, azimuthDeg, lengthM)
        repeat(redo.coerceAtMost(check.steps.size)) { check.steps.removeAt(check.steps.lastIndex) }
        repeat(redo + 1) { check.steps += PointM(sx, sy) }
        check.walkedM += lengthM * (redo + 1.0)
        if (check.walkedM > ENTRY_CHECK_MAX_M) {
            entryCheck = null
            return null
        }
        val net = PointM(check.steps.sumOf { it.x }, check.steps.sumOf { it.y })
        val netM = hypot(net.x, net.y)
        if (netM < ENTRY_CHECK_MIN_M) return null
        val shown = match?.let { Offset(it.shownX, it.shownY) } ?: raw ?: return null
        if (distance(meters(place, shown), graph.position(check.entrance.inside)) >= ENTRY_PROGRESS_RATIO * netM) return null
        val door = graph.position(check.entrance.outside)
        val walked = PointM(door.x + net.x, door.y + net.y)
        val inward = check.entrance.inward
        if (inward != null) {
            // Hod u zgradu ide u pravcu ulaza ka hodniku; uz zid je skoro popreko na njega.
            if ((net.x * inward.x + net.y * inward.y) / netM > cos(Math.toRadians(ENTRY_ALONG_WALL_DEG))) return null
        } else {
            val outline = campus.building(check.entrance.inside.buildingId)
            if (outline != null && outline.contains(walked) && outline.distanceToWallM(walked) >= ENTER_DEPTH_M) return null
        }
        if (gpsGoesIn(check)) return null
        setAnchor(PdrPlace.CAMPUS, relative(PdrPlace.CAMPUS, walked))
        rejectedEntrance = check.entrance.outside
        rejectedEntry = check.entrance.inside.buildingId to check.entrance.outside
        varianceM2 = KNOWN_VARIANCE_M2
        stepsSinceChange = 0
        return PlaceReason.NIJE_USAO
    }

    /**
     * Tačna lokacija posle ulaska ([EntryCheck.gps]) je u zgradi, bar [GPS_DOOR_DEPTH_M] iza vrata sa plana (čvor ulaza u zgradi) u
     * pravcu ulaza i najviše [GPS_DOOR_LATERAL_M] u stranu - ulazak se ne vraća ni kad koraci liče na hod uz zid. Teren 01.12.2026,
     * glavni ulaz MI (ulazak po GPS-u kroz vrata): koraci u predvorju ~60° levo od stvarnog pravca (30.11. ~70° desno - kompas kod tih
     * vrata), pa je posle 4 m ulazak vraćen ("uz zid"), a GPS je tada bio 7,7 m iza vrata, 0,6 m u stranu; korisnik je tačku vratio
     * ručno. Od ulaza kampusa (OSM tačka, 3,3 m u stranu od vrata sa plana) je isti GPS bio 2,8 m u stranu.
     */
    private fun gpsGoesIn(check: EntryCheck): Boolean {
        val fix = check.gps ?: return false
        val inward = check.entrance.inward ?: return false
        val door = graph.position(check.entrance.inside)
        val depth = (fix.point.x - door.x) * inward.x + (fix.point.y - door.y) * inward.y
        val lateral = abs((fix.point.x - door.x) * inward.y - (fix.point.y - door.y) * inward.x)
        return depth >= GPS_DOOR_DEPTH_M && lateral <= GPS_DOOR_LATERAL_M &&
            campus.building(check.entrance.inside.buildingId)?.contains(fix.point) == true
    }

    /** U zgradi: tačka na grafu na kraju hodnika (ulaz/prolaz), a korisnik ide dalje napolje -> prolaz. */
    private fun leaveThroughGateway(): PlaceReason? {
        val match = match ?: return null
        val point = match.point
        val scale = graph.placement(place.buildingId).scale
        fun m(x: Float, y: Float) = PointM(x * scale.widthM.toDouble(), y * scale.heightM.toDouble())
        val onEdge = m(point.x, point.y)
        val free = m(match.x, match.y)
        for (gate in gateways[place].orEmpty()) {
            // Prolaz sa kraka ([Gateway.viaFlight]) samo posle izlaska pravo sa kraka na njegova vrata ([gateAhead]).
            if (gate.viaFlight && landingClimb?.exitGate?.second?.id != gate.node.id) continue
            val other = when (gate.node.id) {
                point.from.id -> point.to
                point.to.id -> point.from
                else -> continue
            }
            val end = m(gate.node.x, gate.node.y)
            if (distance(onEdge, end) > AT_GATE_M) continue
            // Vrata sa strane međupodesta ([Climb.gateFrom]): pravac je od međupodesta, ne od dna kraka (ivica je kosa).
            val side = landingClimb?.takeIf { it.exitGate?.second?.id == gate.node.id }?.gateFrom
            val inner = side?.let { m(it.x, it.y) } ?: m(other.x, other.y)
            // I duž ose plana, kad je poslednja ivica kosa (vrata su u zidu poravnatom sa planom): teren 07.11.2026, glavni ulaz NTP-a,
            // ivica ~28° od ose. Smer ~6° pored hodnika ostavio je slobodnu poziciju ~2 m u stranu, pa je iza vrata duž ivice bila samo
            // 0,5 m (duž ose 1,4 m); korisnik je odmah skrenuo uz zid, tačka je skliznula na hodnik BB - "nije se desio izlazak iz zgrade".
            // Pomeranje čvora da ivica bude prava (build_ntp) je probano: kvari ulaske po tragu koraka (replay: promašaji 4 -> 23 m).
            val square = if (abs(end.x - inner.x) >= abs(end.y - inner.y)) PointM(inner.x, end.y) else PointM(end.x, inner.y)
            val beyond = if (side == null) maxOf(along(free, end, inner, end), along(free, end, square, end)) else along(free, end, inner, end)
            if (beyond < PASS_BEYOND_M) continue
            // Pravac hodnika ka izlazu, u metrima kampusa.
            val start = graph.position(gate.node)
            val back = side?.let { graph.placement(place.buildingId).toMeters(it.x, it.y) } ?: graph.position(other)
            val length = distance(back, start)
            val outward = PointM((start.x - back.x) / length, (start.y - back.y) / length)
            val resume = landingClimb?.takeIf { it.exitGate?.second?.id == gate.node.id }
            val target = targetOf(gate)
            // Nivo po spratu sa koga se dolazi (ne po odredištu): niži nivo istog međupodesta ostaje moguć ([PassageDescent]).
            val descent = if (destination?.buildingId == gate.target.buildingId) null
            else (listOf(gate.target) + gate.alternatives).filter { it.floor < target.floor }.maxByOrNull { it.floor }
            passageDescent = null
            val passage = Passage(place, target, start, graph.position(target), outward, beyond, resume, descent)
            trace?.invoke("prolaz ${gate.node.id} -> ${target.id}${if (resume != null) " (sa međupodesta)" else ""}")
            landingClimb = null
            this.passage = passage
            stepStarts.clear()
            return updatePassage(passage)
        }
        return null
    }

    /**
     * Izlazak kroz spoljna vrata (ulaz zgrade ka kampusu) kad tačka na grafu kasni za korisnikom: slobodna PDR pozicija je iza linije
     * zida sa vratima (duž ose plana) bar [OUTER_DOOR_BEYOND_M], i ona i tačka na grafu su do [OUTER_DOOR_NEAR_M] od vrata, a bar
     * jedan od poslednjih [OUTER_DOOR_STEPS] koraka ide napolje (do [OUTER_DOOR_HEADING_DEG] od pravca kroz zid). Teren 08.11.2026
     * (glavni ulaz NTP-a, kao 07.11.): tačka je bila 1,5 m iza korisnika, na čvoru hodnika pred vratima; on je izašao i odmah skrenuo
     * uz zid, tačka je otišla hodnikom BB, a slobodna pozicija je prešla liniju zida samo 0,5 m ([leaveThroughGateway] traži da tačka
     * stoji na vratima i 1 m) - "izađem dva koraka pre tačke, skrenemo, i onda zato tačka nikad ne izađe".
     */
    private fun leaveThroughOuterDoor(): PlaceReason? {
        val match = match ?: return null
        val scale = graph.placement(place.buildingId).scale
        fun m(x: Float, y: Float) = PointM(x * scale.widthM.toDouble(), y * scale.heightM.toDouble())
        val onEdge = m(match.point.x, match.point.y)
        val free = m(match.x, match.y)
        for (gate in gateways[place].orEmpty()) {
            if (gate.viaFlight || gate.target.type != NodeType.ULAZ || gate.target.isIndoor) continue
            val end = m(gate.node.x, gate.node.y)
            if (distance(onEdge, end) > OUTER_DOOR_NEAR_M || distance(free, end) > OUTER_DOOR_NEAR_M) continue
            val other = graph.neighbors(gate.node.id).map { it.first }
                .firstOrNull { it.buildingId == gate.node.buildingId && it.floor == gate.node.floor } ?: continue
            val inner = m(other.x, other.y)
            val square = if (abs(end.x - inner.x) >= abs(end.y - inner.y)) PointM(inner.x, end.y) else PointM(end.x, inner.y)
            if (distance(square, end) < 0.1) continue
            val beyond = along(free, end, square, end)
            if (beyond < OUTER_DOOR_BEYOND_M) continue
            val out = azimuthOf(end.x - square.x, end.y - square.y)
            if (recentPlanHeadings.none { abs(angleDiffDeg(it, out)) <= OUTER_DOOR_HEADING_DEG }) continue
            val start = graph.position(gate.node)
            val back = graph.position(other)
            val length = distance(back, start).takeIf { it > 0 } ?: continue
            val outward = PointM((start.x - back.x) / length, (start.y - back.y) / length)
            val target = targetOf(gate)
            // Već je iza vrata: prolaz počinje kao da je prešao do njih.
            val passage = Passage(place, target, start, graph.position(target), outward, maxOf(beyond, PASS_BEYOND_M), null)
            trace?.invoke(String.format(Locale.ROOT, "spoljna vrata ${gate.node.id} -> ${target.id} (iza zida %.1f m)", beyond))
            landingClimb = null
            this.passage = passage
            stepStarts.clear()
            return updatePassage(passage)
        }
        return null
    }

    /**
     * Povratak iz prolaza na međupodest ([Passage.resume]) - međupodest pripada oba nivoa zgrade (korisnik, teren 10.10.2026:
     * "treba dodati taj međusprat da bude deo amfiteatara, na oba nivoa"). AMF S1: sa -1 srednjim krakom na podest, nekoliko
     * koraka trem ka Kuli, pa okret nazad - to je okret na podestu, dalje bočnim krakom u prizemlje (pre toga tačka je
     * vraćana na -1). Isti smer kao pre prolaza (došao odozdo -> gore, odozgo -> dole); strana okreta u prolazu bira krak.
     */
    private fun resumeOnLanding(c: Climb, turned: Float): PlaceReason? {
        val from = place.floor
        val to = from + if (c.up) 1 else -1
        if (to !in c.stair.nodes && to !in c.stair.downNodes) return null
        val sense = if (turned >= 0) 1 else -1
        place = PdrPlace(place.buildingId, to)
        c.exitGate = null
        c.exitAhead = false
        c.part = ClimbPart.SECOND
        c.changes++
        c.changedInLeg = true
        c.secondSteps = 0
        c.progress = 0.0
        c.flightHeading = null
        c.straight = 0
        selectVariant(c, if (c.up) sense else -sense)
        climb = c
        watch = StairWalk()
        lastStairChange = StairChange(c.stair.key, c.stair.buildingId, from, to, sense, guessed = false)
        stepsSinceStairChange = 0
        showClimb(c)
        return PlaceReason.STEPENICE
    }

    /**
     * Na vratima prolaza sa međupodesta, pre ulaska u prolaz: okret nazad je okret na podestu, kao povratak iz prolaza
     * ([resumeOnLanding]). Teren 13.10.2026, AMF S1 sa -1: srednjim krakom na podest, 1-2 koraka ka tremu, okret za ~180°
     * i bočnim krakom u prizemlje - tačka je stajala na vratima trema, pa je map-matching vratio niz srednji krak na -1 i
     * hodnikom do glavnog ulaza (lažan izlazak napolje). Posle [LANDING_GATE_STEPS] koraka bez okreta se ne prati.
     * Teren 27.10.2026 (isti put): dva koraka ka tremu, pa okret ulevo postepeno - korak izlaska je već bio −41° od kraka, a okret
     * se merio od njega, pa za 8 koraka nije stigao do [TURN_DONE_DEG] (−102°) i tačka je ostala na vratima trema ("neuspeli
     * prelazak sprata"). Sada se okret meri od smera kraka ([Climb.gateTurned] počinje okretom koraka izlaska).
     */
    private fun turnAtGate(c: Climb, azimuthDeg: Float): PlaceReason? {
        c.lastHeading?.let { c.gateTurned += angleDiffDeg(azimuthDeg, it) }
        c.lastHeading = azimuthDeg
        if (abs(c.gateTurned) >= TURN_DONE_DEG) {
            landingClimb = null
            return resumeOnLanding(c, c.gateTurned)
        }
        if (++c.gateSteps > LANDING_GATE_STEPS) landingClimb = null
        return null
    }

    /**
     * Na vratima prolaza sa međupodesta ([landingClimb]), korak unapred (pravcem vrata, do [GATE_AHEAD_DEG]): tačka ostaje na
     * vratima, a slobodna pozicija ide napred - prolaz počinje ([leaveThroughGateway]). Inače bi korak iskošen ka podestu tačku
     * prebacio na ivicu podesta pored vrata, gde ostaje (AMF S1 -> trem ka Kuli; replay 03.10.2026 posle izmena 16.10.).
     */
    private fun gateStep(c: Climb, azimuthDeg: Float, lengthM: Float): Boolean {
        val (inner, gate) = c.exitGate ?: return false
        val match = match?.takeIf { it.point.to.id == gate.id || it.point.from.id == gate.id } ?: return false
        val a = c.gateFrom?.let { local(it.x, it.y) } ?: local(inner.x, inner.y)
        val b = local(gate.x, gate.y)
        if (abs(angleDiffDeg(headingOnPlan(azimuthDeg), azimuthOf(b.x - a.x, b.y - a.y))) > GATE_AHEAD_DEG) return false
        val scale = graph.placement(place.buildingId).scale
        val (dxM, dyM) = stepVector(place, azimuthDeg, lengthM)
        val moved = match.copy(x = (match.x + dxM / scale.widthM).toFloat(), y = (match.y + dyM / scale.heightM).toFloat())
        this.match = moved
        raw = Offset(moved.x, moved.y)
        walkedX += dxM
        walkedY += dyM
        return true
    }

    /**
     * Korak u prolazu: računa se deo koraka u pravcu izlaza (nazad umanjuje pređeno). Preko pola prolaza i najviše
     * [PASS_END_TURN_M] pred krajem, korak u stranu ([PASS_END_TURN_MIN_DEG]..[PASS_END_TURN_MAX_DEG] od pravca izlaza) završava
     * prolaz: korisnik je stigao i skreće. Teren 13.11.2026 (pasarela AMF -> F, u grafu 2,5 m): posle 1,5 m korisnik je skrenuo
     * ~110° niz krak ka F prizemlju, koraci u stranu nisu povećavali pređeno, pa se tačka vratila u AMF i stajala 12 s na vratima.
     */
    private fun passageStep(passage: Passage, azimuthDeg: Float, lengthM: Float): PlaceReason? {
        val (dx, dy) = stepVector(PdrPlace.CAMPUS, azimuthDeg, lengthM)
        val along = dx * passage.outward.x + dy * passage.outward.y
        val stepM = hypot(dx, dy)
        if (stepM > 0 && passage.doneM >= passage.lengthM / 2 && passage.lengthM - passage.doneM <= PASS_END_TURN_M) {
            val off = Math.toDegrees(kotlin.math.acos((along / stepM).coerceIn(-1.0, 1.0)))
            if (off in PASS_END_TURN_MIN_DEG..PASS_END_TURN_MAX_DEG) {
                trace?.invoke("prolaz ${passage.target.id}: skretanje ${off.toInt()}° pred krajem - stigao")
                passage.doneM = passage.lengthM
                return updatePassage(passage)
            }
        }
        passage.doneM += along
        passage.lastHeading?.let { passage.turned += angleDiffDeg(azimuthDeg, it) }
        passage.lastHeading = azimuthDeg
        return updatePassage(passage)
    }

    private fun updatePassage(passage: Passage): PlaceReason? {
        val before = place
        when {
            passage.doneM >= passage.lengthM -> {
                arriveOnFlight(passage.target)?.let { return it }
                arriveOnLanding(passage.target)?.let { return it }
                moveTo(passage.target)
                passageDescent = passage.descent?.let { PassageDescent(it, walkedX, walkedY) }
                levelChoice = passage.descent?.let { LevelChoice(passage.target, it, walkedX, walkedY) }
                levelPrompt = levelChoice?.let { LevelPrompt(it.main.buildingId, it.main.floor, it.alt.floor) }
                if (passage.target.type == NodeType.ULAZ && !passage.target.isIndoor) exitedEntrance = passage.target
                return PlaceReason.PROLAZ
            }
            // Vratio se u hodnik.
            passage.doneM < -PASS_BEYOND_M -> {
                setAnchor(passage.from, relative(passage.from, passage.start))
                stepsSinceChange = 0
                passage.resume?.let { return resumeOnLanding(it, passage.turned) }
                return PlaceReason.PROLAZ.takeIf { place != before }
            }
        }
        // Do pola puta je pozicija u zgradi iz koje se izlazi, posle u onoj u koju se ulazi.
        val shown = if (passage.doneM < passage.lengthM / 2) passage.from else passage.target.place
        val t = (passage.doneM / passage.lengthM).coerceIn(0.0, 1.0)
        place = shown
        raw = relative(shown, PointM(passage.start.x + (passage.end.x - passage.start.x) * t, passage.start.y + (passage.end.y - passage.start.y) * t))
        match = null
        return PlaceReason.PROLAZ.takeIf { place != before }
    }

    /**
     * Prolaz stiže na vrata do kojih vodi samo krak ([Gateway.viaFlight]; NB I sprat - stakleni prolaz iz Amfiteatara na
     * međupodest između P i I): tačka ide krakom ka spratu vrata, kao da je sa nižeg sprata stigla na međupodest i okrenula se
     * ([resumeOnLanding]). Teren 31.10.2026 (A2 -> 307): u replay-u posle prolaza tačka na čvoru prolaza I sprata nije imala
     * ivicu za map-matching i zalepila se za toalet pored stepeništa. null: nije takav prolaz.
     */
    private fun arriveOnFlight(target: Node): PlaceReason? {
        if (gateways[target.place].orEmpty().none { it.node.id == target.id && it.viaFlight }) return null
        val foot = graph.neighbors(target.id).map { it.first }
            .firstOrNull { it.type == NodeType.STEPENISTE && it.buildingId == target.buildingId && it.floor == target.floor } ?: return null
        val stair = stairs[stairKey(foot)] ?: return null
        val below = target.floor - 1
        if (below !in stair.nodes || foot.id != stair.downNodes[target.floor]?.id) return null
        trace?.invoke("prolaz ${target.id}: krakom na sprat ${target.floor}")
        moveTo(target)
        place = PdrPlace(target.buildingId, below)
        val sense = pathUpTurns[stair.key] ?: 1
        val c = Climb(stair, StairWalk(), sense = sense).apply { up = true; part = ClimbPart.LANDING; fromPassage = true }
        resumeOnLanding(c, sense * 180f)
        // Smer kraka sa crteža (od međupodesta ka spratu), u magnetskom azimutu kao koraci.
        pathOf(c)?.let { p ->
            val a = local(p[2].x, p[2].y)
            val b = local(p[3].x, p[3].y)
            c.approach = normalizeDeg(azimuthOf(b.x - a.x, b.y - a.y) - headingBiasDeg + planUp.getValue(place.buildingId))
        }
        return PlaceReason.PROLAZ
    }

    /**
     * Prolaz stiže na podest sa koga krak vodi NANIŽE na sprat prolaza (AMF −1: trem iz Kule -> podest S1 -> srednji krak u
     * suteren; ivica podest - dno kraka je HOD sa stepenicima): tačka ide krakom naniže, kao da je sa višeg sprata stigla na
     * međupodest i okrenula se ([resumeOnLanding]). Teren 03.11.2026 (Kula -> Biblioteka): tačka je srednji krak (13 gazišta, u
     * grafu 3,5 m) prešla kao hodnik - punim koracima - i otišla hodnikom −1 12 m ispred korisnika, koji je po znaku ubrzanja
     * tek silazio krakom. null: nije takav prolaz.
     * Isto i prolaz koji je u grafu za lociranje vezan pravo za hodnik ([flightFeet]; F prizemlje - pasarela). Teren 25.11.2026 (AMF -> F 006):
     * korisnik je sa pasarele išao niz krak, a tačka je 10 koraka stajala na ravnoj vezi kod pasarele (linija rute preko podesta u hodnik -
     * "nemoguća putanja") pa preskočila 8 m u hol ("teleportuje dole").
     */
    private fun arriveOnLanding(target: Node): PlaceReason? {
        val foot = flightFeet[target.id] ?: run {
            val landing = graph.neighbors(target.id).map { it.first }
                .firstOrNull { it.type == NodeType.HODNIK && it.buildingId == target.buildingId && it.floor == target.floor } ?: return null
            graph.neighbors(landing.id).map { it.first }.firstOrNull {
                it.type == NodeType.STEPENISTE && it.floor == target.floor && graph.edge(landing.id, it.id)?.steps == true
            } ?: return null
        }
        val stair = stairs[stairKey(foot)] ?: return null
        val above = target.floor + 1
        if (foot.id != stair.nodes[target.floor]?.id || (above !in stair.nodes && above !in stair.downNodes)) return null
        if (pathsOf(stair, target.floor) == null) return null
        trace?.invoke("prolaz ${target.id}: krakom naniže na sprat ${target.floor}")
        moveTo(target)
        place = PdrPlace(target.buildingId, above)
        val sense = pathUpTurns[stair.key] ?: 1
        val c = Climb(stair, StairWalk(), sense = sense).apply { up = false; part = ClimbPart.LANDING; fromPassage = true }
        if (target.id in flightFeet) c.backGate = innerOf(target)?.let { it to target }
        // Silazak: okret na međupodestu je suprotan okretu pri penjanju.
        resumeOnLanding(c, -sense * 180f)
        // Smer kraka sa crteža (od međupodesta ka spratu), u magnetskom azimutu kao koraci.
        pathOf(c)?.let { p ->
            val a = local(p[1].x, p[1].y)
            val b = local(p[0].x, p[0].y)
            c.approach = normalizeDeg(azimuthOf(b.x - a.x, b.y - a.y) - headingBiasDeg + planUp.getValue(place.buildingId))
        }
        return PlaceReason.PROLAZ
    }

    /** GPS je potvrdio izlazak: na ulazu ako je PDR bio blizu njega, inače na GPS lokaciji. */
    private fun exitByGps(fix: GpsFix) {
        val here = meters(place, match?.let { Offset(it.shownX, it.shownY) } ?: raw ?: return, local = true)
        val gate = gateways[place].orEmpty()
            .filter { it.target.type == NodeType.ULAZ && !it.target.isIndoor }
            .minByOrNull { distance(meters(place, Offset(it.node.x, it.node.y), local = true), here) }
            ?.takeIf { distance(meters(place, Offset(it.node.x, it.node.y), local = true), here) <= GPS_EXIT_GATE_M }
        if (gate != null) {
            moveTo(gate.target)
            exitedEntrance = gate.target
        } else {
            setAnchor(PdrPlace.CAMPUS, relative(PdrPlace.CAMPUS, fix.point))
            varianceM2 = (fix.accuracyM * fix.accuracyM).toDouble()
            stepsSinceChange = 0
        }
    }

    private fun buildGateways(): Map<PdrPlace, List<Gateway>> {
        val result = HashMap<PdrPlace, MutableList<Gateway>>()
        for (node in graph.nodes.filter { it.isIndoor }) {
            // Prolaz do koga se stiže samo ivicom za rutu ([BuildingGraph.routeOnly]: krak do prolaza) je kapija samo za izlazak
            // pravo sa kraka naniže ([Gateway.viaFlight], [gateAhead]); map-matching i ostale kapije ga ne vide.
            val inside = graph.neighbors(node.id).filter { it.first.buildingId == node.buildingId }
            val viaFlight = inside.isNotEmpty() && inside.all { (n, _) -> graph.edge(node.id, n.id)?.let(graph::routeOnly) == true }
            for ((next, type) in graph.neighbors(node.id)) {
                if (type != EdgeType.HOD || next.buildingId == node.buildingId) continue
                // Spojni prolaz kampusa (K-P-...) vodi dalje u drugu zgradu sa planom; ako je nema (ITC), na kampus.
                val beyond = if (next.isIndoor || next.type != NodeType.PROLAZ) emptyList() else {
                    graph.neighbors(next.id).map { it.first }
                        .filter { it.isIndoor && it.buildingId != node.buildingId }
                        .sortedWith(compareBy({ abs(it.floor - node.floor) }, { it.floor }))
                }
                // Čvor prolaza kampusa (težište OSM spojnog dela) nije na putu kojim se hoda - preskače se.
                result.getOrPut(node.place) { mutableListOf() } += Gateway(node, beyond.firstOrNull() ?: next, beyond.drop(1), viaFlight)
            }
        }
        return result
    }

    /** Metri plana mesta [place]: [local] = bez smeštaja (za sidro i korake), inače metri kampusa. */
    private fun meters(place: PdrPlace, p: Offset, local: Boolean = false): PointM {
        val placement = graph.placement(place.buildingId)
        return if (local) {
            PointM(p.x * placement.scale.widthM.toDouble(), p.y * placement.scale.heightM.toDouble())
        } else {
            placement.toMeters(p.x, p.y)
        }
    }

    private fun relative(place: PdrPlace, p: PointM): Offset =
        graph.placement(place.buildingId).toRelative(p).let { (x, y) -> Offset(x, y) }

    private val Node.isIndoor: Boolean get() = indoorBuilding(buildingId) != null

    private val Node.place: PdrPlace get() = if (isIndoor) PdrPlace(buildingId, floor) else PdrPlace.CAMPUS
}

private fun distance(a: PointM, b: PointM) = hypot(a.x - b.x, a.y - b.y)

/**
 * Pravo stepenište (AMF S2: dva kraka u nizu): drugi krak ide istim smerom kao prvi. Kod stepeništa sa okretom su suprotni.
 */
private fun isStraight(path: List<PlanPoint>): Boolean {
    val (a, b, c, d) = path
    return (b.x - a.x) * (d.x - c.x) + (b.y - a.y) * (d.y - c.y) > 0
}

/** Strana okreta pri penjanju putanjom [path] (+1 u smeru kazaljke; 0 za pravo stepenište). */
private fun upTurnOf(path: List<PlanPoint>): Int {
    if (isStraight(path)) return 0
    val (a, b, c) = path
    // Ugao u relativnim koordinatama (x udesno, y naniže) ima isti znak kao u metrima.
    return if ((b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) > 0) 1 else -1
}

/** Tačka na izlomljenoj liniji [points] na delu [t] (0..1) njene dužine (u relativnim koordinatama plana [scale]). */
private fun pointAlong(points: List<PlanPoint>, t: Double, widthM: Double, heightM: Double): Offset {
    val lengths = points.zipWithNext { p, q -> hypot((q.x - p.x) * widthM, (q.y - p.y) * heightM) }
    var rest = lengths.sum() * t.coerceIn(0.0, 1.0)
    for ((i, length) in lengths.withIndex()) {
        if (rest <= length || i == lengths.lastIndex) {
            val k = if (length > 0) (rest / length).coerceIn(0.0, 1.0).toFloat() else 0f
            val (p, q) = points[i] to points[i + 1]
            return Offset(p.x + (q.x - p.x) * k, p.y + (q.y - p.y) * k)
        }
        rest -= length
    }
    return Offset(points.last().x, points.last().y)
}

/** Koliko je [p] od [origin] u pravcu [from] -> [to] (m); 0 ako pravca nema. */
private fun along(p: PointM, origin: PointM, from: PointM, to: PointM): Double {
    val length = distance(from, to).takeIf { it > 0 } ?: return 0.0
    return ((p.x - origin.x) * (to.x - from.x) + (p.y - origin.y) * (to.y - from.y)) / length
}

/** Azimut vektora u metrima plana (x udesno, y naniže): 0 = gore, u smeru kazaljke. */
private fun azimuthOf(dx: Double, dy: Double): Float = Math.toDegrees(atan2(dx, -dy)).toFloat()
