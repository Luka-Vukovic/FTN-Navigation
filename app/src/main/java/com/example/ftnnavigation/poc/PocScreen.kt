package com.example.ftnnavigation.poc

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.example.ftnnavigation.campus.CAMPUS_ID
import com.example.ftnnavigation.campus.CampusBuilding
import com.example.ftnnavigation.campus.GpsFix
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ftnnavigation.R
import com.example.ftnnavigation.campus.AMENITY_TOALET
import com.example.ftnnavigation.campus.AMENITY_UCENJE
import com.example.ftnnavigation.campus.BuildingCategory
import com.example.ftnnavigation.campus.ROOM_HOURS
import com.example.ftnnavigation.campus.CampusData
import com.example.ftnnavigation.campus.RouteTarget
import com.example.ftnnavigation.campus.quickDestinations
import com.example.ftnnavigation.campus.roomBuildingNames
import com.example.ftnnavigation.campus.roomsNearFirst
import com.example.ftnnavigation.campus.nextManeuver
import com.example.ftnnavigation.campus.routeSteps
import com.example.ftnnavigation.campus.StepKind
import com.example.ftnnavigation.campus.searchDestinations
import com.example.ftnnavigation.campus.destinationLabel
import com.example.ftnnavigation.graph.BuildingGraph
import com.example.ftnnavigation.graph.Node
import com.example.ftnnavigation.graph.NodeType
import com.example.ftnnavigation.graph.AmfPlan
import com.example.ftnnavigation.graph.IndoorBuilding
import com.example.ftnnavigation.graph.FPlan
import com.example.ftnnavigation.graph.DggPlan
import com.example.ftnnavigation.graph.ItcPlan
import com.example.ftnnavigation.graph.MiPlan
import com.example.ftnnavigation.graph.KulaPlan
import com.example.ftnnavigation.graph.NbPlan
import com.example.ftnnavigation.graph.NtpPlan
import com.example.ftnnavigation.graph.PlanPoint
import com.example.ftnnavigation.graph.indoorBuilding
import com.example.ftnnavigation.graph.Route
import com.example.ftnnavigation.schedule.RoomSchedule
import com.example.ftnnavigation.settings.FloorChange
import com.example.ftnnavigation.ui.components.FtnTopAppBar
import com.example.ftnnavigation.ui.theme.FTNNavigationTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ekran Mapa. Dok praćenje ne radi, kači samo orijentaciju (smer za prikaz); za vreme praćenja
 * senzore drži [PocViewModel] nezavisno od ekrana. GPS radi dok je Mapa na ekranu (i za vreme
 * praćenja); dozvola za lokaciju se traži pri otvaranju Mape.
 */
@Composable
fun PocRoute(
    viewModel: PocViewModel = viewModel(),
    roomSchedule: RoomSchedule? = null,
) {
    val state = viewModel.state
    val context = LocalContext.current

    PdrHeadingEffect(
        enabled = !state.isTracking,
        direction = viewModel.walkingDirection,
        onHeading = viewModel::onHeading,
    )

    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.onLocationPermissionResult()
    }
    LaunchedEffect(Unit) {
        if (!GpsSession.hasPermission(context)) locationPermission.launch(GpsSession.PERMISSIONS)
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.onMapVisible(true)
        onPauseOrDispose { viewModel.onMapVisible(false) }
    }

    PocScreen(
        state = state,
        campus = viewModel.campus,
        graph = viewModel.graph,
        mode = viewModel.mode,
        floor = viewModel.mode.building?.let(viewModel::floorOf) ?: 0,
        gps = viewModel.gps,
        currentBuilding = viewModel.currentBuilding,
        destination = viewModel.destination,
        target = viewModel.target,
        route = viewModel.route,
        routeStart = viewModel.routeStart,
        canStartTracking = viewModel.canStartTracking,
        roomSchedule = roomSchedule,
        autoRotateMap = viewModel.autoRotateMap,
        floorChange = viewModel.floorChange,
        crowdPercent = viewModel.routeCrowdPercent,
        onModeChange = viewModel::selectMode,
        onFloorChange = viewModel::selectFloor,
        onDestinationChange = viewModel::selectDestination,
        onPickStartToggle = viewModel::togglePickStart,
        onMapTap = viewModel::setPosition,
        onTrackingToggle = viewModel::toggleTracking,
        onReset = viewModel::reset,
        onSnapToggle = viewModel::toggleSnapToGraph,
        onHeadingCorrectionToggle = viewModel::toggleHeadingCorrection,
        onShowPlace = viewModel::showPlace,
        favorites = viewModel.favorites,
        recents = viewModel.recents,
        onToggleFavorite = viewModel::toggleFavorite,
        plan = viewModel.plan,
        onPlanStep = viewModel::stepPlan,
        developerMode = viewModel.developerMode,
        routeBends = viewModel.routeBends,
        routeStairLegs = viewModel.routeStairLegs,
        onRoomPicked = viewModel::setPositionAtRoom,
    )
}

@Composable
fun PocScreen(
    state: PocUiState,
    campus: CampusData?,
    graph: BuildingGraph?,
    mode: MapMode,
    floor: Int,
    gps: GpsFix?,
    currentBuilding: CampusBuilding?,
    destination: String?,
    target: RouteTarget?,
    route: Route?,
    routeStart: RouteStart,
    /** Promena sprata iz Podešavanja - baner piše kad je ruta po njoj nemoguća. */
    floorChange: FloorChange = FloorChange.UOBICAJENO,
    /** Gužva između časova na ruti (procenat sporijeg hoda) - baner je piše; null = nema vredne pomena. */
    crowdPercent: Int? = null,
    canStartTracking: Boolean,
    roomSchedule: RoomSchedule?,
    /** Mapa se okreće po smeru korisnika (podešavanje). */
    autoRotateMap: Boolean,
    onModeChange: (MapMode) -> Unit,
    onFloorChange: (Int) -> Unit,
    onDestinationChange: (String?) -> Unit,
    onPickStartToggle: () -> Unit,
    onMapTap: (Offset) -> Unit,
    onTrackingToggle: () -> Unit,
    onReset: () -> Unit,
    onSnapToggle: () -> Unit,
    onHeadingCorrectionToggle: () -> Unit,
    /** Mapa prikazuje mesto čvora (korak uputstva): plan zgrade na njegovom spratu ili kampus. */
    onShowPlace: (Node) -> Unit,
    /** Omiljena i nedavna odredišta (vrh izbora odredišta; zvezdica i u pop-up-u sale/zgrade). */
    favorites: List<String> = emptyList(),
    recents: List<String> = emptyList(),
    onToggleFavorite: (String) -> Unit = {},
    /** Plan dana: prikazana ruta i strelice za prethodnu/sledeću ([onPlanStep] −1/+1); null - obična ruta. */
    plan: ShownPlan? = null,
    onPlanStep: (Int) -> Unit = {},
    /** Režim za razvoj (Podešavanja): graf, brojači, prekidači za teren, čista PDR tačka, GPS uz poziciju. */
    developerMode: Boolean = false,
    /** Savijanje linije rute krakom do prolaza sa međupodesta ([flightBends]). */
    routeBends: Map<Pair<String, String>, Offset> = emptyMap(),
    /** Linija rute krakovima stepeništa do međupodesta, sve varijante ([stairLegVariants]). */
    routeStairLegs: Map<Pair<String, String>, List<List<PlanPoint>>> = emptyMap(),
    /** "Ovde sam" izborom prostorije pored sebe (umesto dodira na mapi) - pozicija na vratima sale. */
    onRoomPicked: (String) -> Unit = {},
) {
    var showDestinations by rememberSaveable { mutableStateOf(false) }
    // "Ovde sam": izbor prostorije pored sebe umesto dodira na mapi.
    var showRoomPicker by rememberSaveable { mutableStateOf(false) }
    var showSteps by rememberSaveable { mutableStateOf(false) }
    // Ruta se menja sa svakim korakom (PDR) - uputstvo i sledeći manevar na kartici uvek kreću od trenutne pozicije.
    // Uz stepenice i lift i onaj drugi pored njih (NTP), osim kad je promena sprata ograničena ("Bez stepenica", "Bez lifta").
    val pairedVerticals = floorChange == FloorChange.UOBICAJENO || floorChange == FloorChange.NAJBRZE
    val steps = remember(route, graph, campus, pairedVerticals) {
        if (route != null && graph != null && campus != null) routeSteps(route, graph, campus, pairedVerticals) else emptyList()
    }
    // Zgrada čiji je natpis držan na mapi kampusa - pop-up sa opisom.
    var infoBuildingId by rememberSaveable { mutableStateOf<String?>(null) }
    // Sala čiji je natpis držan na planu zgrade - pop-up sa radnim vremenom / zauzetošću.
    var infoRoomId by rememberSaveable { mutableStateOf<String?>(null) }
    Scaffold(
        topBar = {
            FtnTopAppBar(
                title = stringResource(R.string.poc_title),
                subtitle = mode.building?.let { stringResource(it.locationRes(), floorName(floor)) }
                    ?: stringResource(R.string.map_campus_location),
            )
        },
    ) { innerPadding ->
        // Samo gornji padding - donji panel sam rešava navigation bar da bi mu pozadina išla do ivice.
        Column(Modifier.padding(top = innerPadding.calculateTopPadding()).fillMaxSize()) {
            MapModeSelector(mode, currentBuilding, onModeChange)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val building = mode.building
                val place = state.pdrPlace
                val pdrHere = building != null && building.buildingId == place.buildingId && floor == place.floor
                // Smer je u odnosu na "gore" plana pozicije; za auto-rotaciju u odnosu na "gore" prikazane mape.
                val mapHeadingDeg = graph?.let {
                    val shownId = building?.buildingId ?: CAMPUS_ID
                    state.headingDeg + (it.placement(place.buildingId).rotationDeg - it.placement(shownId).rotationDeg).toFloat()
                }
                when {
                    building == null -> if (campus != null) CampusMap(
                        campus = campus,
                        graph = graph,
                        route = route,
                        routeStart = routeStart,
                        pdrBuildingId = place.buildingId,
                        position = state.position,
                        gps = gps,
                        headingDeg = state.headingDeg,
                        autoRotate = autoRotateMap,
                        mapHeadingDeg = mapHeadingDeg,
                        isPickingPosition = state.isPickingStart,
                        showGpsBesidePosition = developerMode,
                        onTap = onMapTap,
                        onBuildingLongPress = { infoBuildingId = it.id },
                        modifier = Modifier.fillMaxSize(),
                    )
                    else -> {
                        // PDR pozicija je na spratu na kome je postavljen start; start se bira na bilo kom planu.
                        FloorPlan(
                            building = building,
                            floor = floor,
                            graph = graph,
                            route = route,
                            routeBends = routeBends,
                            routeStairLegs = routeStairLegs,
                            pairedVerticals = steps.mapNotNull { s -> s.alternative?.let { it to (s.kind == StepKind.STEPENICE) } },
                            position = state.position.takeIf { pdrHere },
                            rawPosition = state.rawPosition.takeIf { pdrHere && developerMode },
                            userInBuilding = state.rawPosition?.takeIf { building.buildingId == place.buildingId }?.let { place.floor to it },
                            showGraph = developerMode,
                            headingDeg = state.headingDeg,
                            autoRotate = autoRotateMap,
                            mapHeadingDeg = mapHeadingDeg,
                            isPickingStart = state.isPickingStart,
                            onTap = onMapTap,
                            onRoomLongPress = { infoRoomId = it.id },
                            // Širok plan: bez ovoga birač sprata prekriva kraj zgrade.
                            modifier = Modifier.fillMaxSize().padding(end = FLOOR_SELECTOR_SPACE),
                        )
                        FloorSelector(
                            floors = building.floors,
                            selected = floor,
                            routeFloors = route.floorsIn(building.buildingId),
                            onSelect = onFloorChange,
                            modifier = Modifier.align(Alignment.CenterEnd).padding(12.dp),
                        )
                    }
                }
                // Na planu: ako je pozicija na drugom planu (ili napolju), piše gde je. Kampus crta poziciju sa svakog plana.
                val hint = when {
                    state.isPickingStart -> stringResource(R.string.poc_hint_pick_start)
                    building != null && state.position == null -> stringResource(R.string.poc_hint_no_start)
                    building != null && !pdrHere -> place.building?.let {
                        stringResource(R.string.poc_hint_position_elsewhere, stringResource(it.locationRes(), floorName(place.floor)))
                    } ?: stringResource(R.string.poc_hint_position_outside)
                    // "Ovde sam" bez praćenja: tačka bez Start-a ne prati korake (i na mapi kampusa).
                    state.startReminder -> stringResource(R.string.poc_hint_start_tracking)
                    else -> null
                }
                // Ruta je u donjem panelu - gore je samo kratka napomena, da mapa ostane slobodna.
                if (hint != null) HintBanner(hint, Modifier.align(Alignment.TopCenter).padding(12.dp))
                if (mode.building != null && developerMode) {
                    // Prekidači za teren, jedan iznad drugog (u redu ne staju pored birača sprata). Ispravka smera
                    // tek kad postoji pozicija - pre toga nema šta da ispravi.
                    val chipColors = FilterChipDefaults.filterChipColors(containerColor = MaterialTheme.colorScheme.surface)
                    Column(Modifier.align(Alignment.BottomStart).padding(12.dp)) {
                        if (state.rawPosition != null) {
                            FilterChip(
                                selected = state.applyHeadingCorrection,
                                onClick = onHeadingCorrectionToggle,
                                label = {
                                    Text(
                                        state.headingErrorDeg?.let {
                                            stringResource(R.string.poc_heading_correction_value, it.roundToInt())
                                        } ?: stringResource(R.string.poc_heading_correction),
                                    )
                                },
                                colors = chipColors,
                            )
                        }
                        FilterChip(
                            selected = state.snapToGraph,
                            onClick = onSnapToggle,
                            label = { Text(stringResource(R.string.poc_snap_to_graph)) },
                            colors = chipColors,
                        )
                    }
                }
            }
            ControlPanel(
                state = state,
                developerMode = developerMode,
                canPickPosition = graph != null,
                canStartTracking = canStartTracking,
                onPickStartToggle = onPickStartToggle,
                onTrackingToggle = onTrackingToggle,
                onReset = onReset,
            ) {
                if (state.isPickingStart) {
                    // Dok se označava pozicija: umesto odredišta izbor prostorije pored sebe (ko se ne nađe na mapi).
                    OutlinedButton(
                        onClick = { showRoomPicker = true },
                        enabled = graph != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(painterResource(R.drawable.ic_meeting_room), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.poc_pick_room))
                    }
                } else if (destination != null) {
                    RouteCard(
                        destination = destination,
                        target = target,
                        route = route,
                        nextStep = campus?.let { c -> nextManeuver(steps)?.let { nextManeuverText(it, c) } },
                        routeStart = routeStart,
                        plan = plan,
                        onPlanStep = onPlanStep,
                        floorChange = floorChange,
                        crowdPercent = crowdPercent,
                        developerMode = developerMode,
                        onChange = { showDestinations = true },
                        onShowSteps = { showSteps = true },
                        onClear = { onDestinationChange(null) },
                    )
                } else {
                    OutlinedButton(onClick = { showDestinations = true }, modifier = Modifier.fillMaxWidth()) {
                        Icon(painterResource(R.drawable.ic_place), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.route_choose_destination))
                    }
                }
            }
        }
    }
    if (showDestinations && graph != null && campus != null) {
        DestinationSheet(
            buildings = campus.named(BuildingCategory.FTN).mapNotNull { it.name },
            services = campus.named(BuildingCategory.SLUZBA).mapNotNull { it.name },
            rooms = graph.rooms.mapNotNull { it.name }.sorted(),
            roomBuildings = remember(graph, campus) { roomBuildingNames(graph, campus) },
            roomNodes = remember(graph) { graph.rooms.associateBy { it.name!! } },
            favorites = favorites,
            recents = recents,
            onToggleFavorite = onToggleFavorite,
            selected = destination,
            onSelect = {
                onDestinationChange(it)
                showDestinations = false
            },
            onDismiss = { showDestinations = false },
        )
    }
    if (showRoomPicker && state.isPickingStart && graph != null && campus != null) {
        // Samo sale (zgrada ili služba nije mesto za tačku), prvo sale prikazanog sprata; bez omiljenih (to su odredišta).
        DestinationSheet(
            buildings = emptyList(),
            services = emptyList(),
            rooms = remember(graph, mode, floor) { roomsNearFirst(graph.rooms, mode.building?.buildingId, floor) },
            roomBuildings = remember(graph, campus) { roomBuildingNames(graph, campus) },
            roomNodes = remember(graph) { graph.rooms.associateBy { it.name!! } },
            favorites = emptyList(),
            recents = emptyList(),
            onToggleFavorite = {},
            selected = null,
            onSelect = { name ->
                showRoomPicker = false
                name?.let(onRoomPicked)
            },
            onDismiss = { showRoomPicker = false },
            title = stringResource(R.string.poc_pick_room_title),
            showFavorites = false,
        )
    }
    if (showSteps && route != null && campus != null) {
        RouteStepsSheet(
            steps = steps,
            campus = campus,
            onShow = {
                onShowPlace(it.node)
                showSteps = false
            },
            onDismiss = { showSteps = false },
        )
    }
    val infoBuilding = infoBuildingId?.let { campus?.building(it) }
    if (infoBuilding != null) {
        BuildingInfoDialog(
            building = infoBuilding,
            isFavorite = infoBuilding.name in favorites,
            onToggleFavorite = infoBuilding.name?.let { name -> { onToggleFavorite(name) } },
            onRoute = infoBuilding.name?.takeIf { graph != null }?.let { name ->
                {
                    onDestinationChange(name)
                    infoBuildingId = null
                }
            },
            onDismiss = { infoBuildingId = null },
        )
    }
    val infoRoom = infoRoomId?.let { graph?.node(it) }
    val infoRoomBuilding = infoRoom?.let { indoorBuilding(it.buildingId) }
    val infoRoomName = infoRoom?.name
    if (infoRoomBuilding != null && infoRoomName != null) {
        RoomInfoDialog(
            name = infoRoomName,
            location = stringResource(infoRoomBuilding.locationRes(), floorName(infoRoom.floor)),
            hours = ROOM_HOURS[infoRoomName],
            schedule = roomSchedule,
            isFavorite = infoRoomName in favorites,
            onToggleFavorite = { onToggleFavorite(infoRoomName) },
            onRoute = {
                onDestinationChange(infoRoomName)
                infoRoomId = null
            },
            onDismiss = { infoRoomId = null },
        )
    }
}

/**
 * Slika sprata [floor] zgrade [building] sa pan/zoom gestovima, grafom tog sprata, rutom i
 * markerom korisnika. [position] je pozicija na grafu; [rawPosition] (čist PDR, bez
 * map-matching-a) je bleda tačka za poređenje. Graf (hodnici, vrata, tačke sala) samo uz [showGraph] - natpisi sala uvek.
 * Zum ostaje pri promeni sprata iste zgrade.
 * Uz [autoRotate] plan se okreće po smeru korisnika [mapHeadingDeg] (u odnosu na "gore" ovog plana; null = ne zna se).
 */
@Composable
private fun FloorPlan(
    building: IndoorBuilding,
    floor: Int,
    graph: BuildingGraph?,
    route: Route?,
    routeBends: Map<Pair<String, String>, Offset>,
    routeStairLegs: Map<Pair<String, String>, List<List<PlanPoint>>>,
    /** Upareni lift / stepenište uz promenu sprata ([com.example.ftnnavigation.campus.RouteStep.alternative]); true = lift. */
    pairedVerticals: List<Pair<Node, Boolean>>,
    position: Offset?,
    rawPosition: Offset?,
    /** Sprat i slobodna PDR pozicija korisnika kad je u ovoj zgradi (i na drugom spratu) - izbor bočnog kraka linije rute. */
    userInBuilding: Pair<Int, Offset>?,
    showGraph: Boolean,
    headingDeg: Float,
    autoRotate: Boolean,
    mapHeadingDeg: Float?,
    isPickingStart: Boolean,
    onTap: (Offset) -> Unit,
    onRoomLongPress: (Node) -> Unit,
    modifier: Modifier = Modifier,
) {
    val buildingId = building.buildingId
    val painter = painterResource(building.floorDrawable(floor))
    // Zum ostaje pri promeni sprata iste zgrade.
    val zoom = rememberZoomPanState(maxScale = 6f, buildingId)
    AutoRotateEffect(zoom, autoRotate && mapHeadingDeg != null, mapHeadingDeg ?: 0f)
    val floorNames = ALL_FLOORS.associateWith { floorName(it) }
    val colors = MaterialTheme.colorScheme
    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurface, lineHeight = TextUnit.Unspecified)
    val haptics = LocalHapticFeedback.current
    val currentOnRoomLongPress by rememberUpdatedState(onRoomLongPress)
    val rooms = remember(graph, buildingId, floor) { graph?.roomsOn(buildingId, floor).orEmpty() }

    Box(
        modifier = modifier
            .clipToBounds()
            .zoomPanGestures(zoom),
        contentAlignment = Alignment.Center,
    ) {
        // Marker i tap koordinate su u koordinatama slike jer su unutar zoomPanLayer-a (graphicsLayer).
        Box(
            Modifier
                .zoomPanLayer(zoom, aspect = painter.intrinsicSize.width / painter.intrinsicSize.height)
                // Posle zoomPanLayer (graphicsLayer): dodir stiže u koordinatama plana (zum, rotacija i pomeraj već skinuti).
                .pointerInput(isPickingStart, onTap, rooms, building, showGraph) {
                    if (isPickingStart) {
                        detectTapGestures { tap ->
                            onTap(Offset(tap.x / size.width, tap.y / size.height))
                        }
                    } else {
                        detectTapGestures(
                            onLongPress = { at ->
                                val k = 1f / zoom.scale
                                val slop = LABEL_TOUCH_SLOP.toPx() * k
                                val rotation = zoom.rotationDeg
                                val hit = placeRoomLabels(rooms, building, size.toSize(), textMeasurer, labelStyle, rotation, centered = !showGraph)
                                    .filter {
                                        Rect(it.topLeft, it.layout.size.toSize()).inflate(slop).contains(it.inLabelFrame(at, rotation)) ||
                                            (it.dot - at).getDistance() <= ROOM_DOT_RADIUS.toPx() * k + slop
                                    }
                                    .minByOrNull {
                                        (it.topLeft + it.layout.size.toSize().center - it.inLabelFrame(at, rotation)).getDistanceSquared()
                                    }
                                if (hit != null) {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    currentOnRoomLongPress(hit.node)
                                }
                            },
                        )
                    }
                },
        ) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
            if (graph != null) {
                Canvas(Modifier.fillMaxSize()) {
                    drawGraph(
                        graph, building, floor, rooms, showGraph, colors.primary, colors.secondary, textMeasurer, labelStyle,
                        1f / zoom.scale, zoom.rotationDeg,
                    )
                }
            }
            if (route != null) {
                val changeStyle = MaterialTheme.typography.labelMedium.copy(
                    color = colors.onPrimary,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = TextUnit.Unspecified,
                )
                val up = stringResource(R.string.route_floor_change_up, "%s")
                val down = stringResource(R.string.route_floor_change_down, "%s")
                val altLift = stringResource(R.string.route_floor_change_alt_lift)
                val altStairs = stringResource(R.string.route_floor_change_alt_stairs)
                val altStyle = changeStyle.copy(color = colors.primary)
                Canvas(Modifier.fillMaxSize()) {
                    drawRoute(
                        route, routeBends, routeStairLegs, { id -> graph?.node(id) }, buildingId, floor, position, userInBuilding,
                        colors.primary, colors.secondary, 1f / zoom.scale,
                    )
                    drawFloorChanges(
                        route, buildingId, floor, colors.primary, textMeasurer, changeStyle, 1f / zoom.scale, zoom.rotationDeg,
                    ) { from, to ->
                        (if (to > from) up else down).format(floorNames.getValue(to))
                    }
                    for ((node, lift) in pairedVerticals) {
                        if (node.buildingId != buildingId || node.floor != floor) continue
                        drawFloorBubble(
                            Offset(node.x * size.width, node.y * size.height), if (lift) altLift else altStairs, colors.primary,
                            textMeasurer, altStyle, 1f / zoom.scale, zoom.rotationDeg, filled = false,
                        )
                    }
                }
            }
            if (position != null) {
                val color = colors.primary
                Canvas(Modifier.fillMaxSize()) {
                    if (rawPosition != null && rawPosition != position) {
                        val raw = Offset(rawPosition.x * size.width, rawPosition.y * size.height)
                        drawCircle(color.copy(alpha = 0.35f), radius = 4.dp.toPx() / zoom.scale, center = raw)
                    }
                    val center = Offset(position.x * size.width, position.y * size.height)
                    // Delimo sa scale da bi marker ostao iste veličine na ekranu pri zumiranju.
                    drawUserMarker(center, headingDeg, color, 1f / zoom.scale)
                }
            }
        }
    }
}

/** Svi spratovi zgrada sa planom (NB -1 ... 5, AMF -1 ... 1, Kula 0 ... 9, NTP 0 ... 5, F 0 ... 3, MI 0 ... 1, ITC -1 ... 4, DGG 0 ... 3). */
private val ALL_FLOORS = -1..9

/** "Nastavni blok · %s" i sl. - podnaslov Mape za zgradu. */
@StringRes
internal fun IndoorBuilding.locationRes(): Int = when (this) {
    NbPlan -> R.string.nb_location
    AmfPlan -> R.string.amf_location
    KulaPlan -> R.string.kula_location
    NtpPlan -> R.string.ntp_location
    FPlan -> R.string.f_location
    MiPlan -> R.string.mi_location
    ItcPlan -> R.string.itc_location
    DggPlan -> R.string.dgg_location
}

/** Spratovi kroz koje ruta prolazi u zgradi [buildingId]. */
private fun Route?.floorsIn(buildingId: String): Set<Int> =
    this?.nodes.orEmpty().filter { it.buildingId == buildingId }.map { it.floor }.toSet()

/** "suteren" / "prizemlje" / "3. sprat". */
@Composable
internal fun floorName(floor: Int): String = when {
    floor < 0 -> stringResource(R.string.floor_basement)
    floor == 0 -> stringResource(R.string.floor_ground)
    else -> stringResource(R.string.floor_number, floor)
}

/** Koliko oko natpisa sale se još računa kao držanje natpisa. */
private val LABEL_TOUCH_SLOP = 8.dp

private val ROOM_DOT_RADIUS = 5.dp

/** Bočni krakovi podjednako blizu ([nearestLegVariant]): razlika rastojanja manja od ovog dela širine plana (AMF: ~0,8 m). */
private const val LEG_TIE_FRACTION = 0.01f

/** Čvor rute do ovoliko od linije kraka je na njoj ([legBackTo]). */
private val ROUTE_ON_LEG_TOLERANCE = 3.dp

/** Linija rute preko vrata prolaza kroz koji ruta napušta zgradu (na ekranu, bez obzira na zum). */
private val EXIT_STUB = 24.dp

/** Natpis toaleta na planu (toaleti nemaju naziv). */
private const val TOILET_LABEL = "WC"

/** Natpis stola za učenje na planu (nije prostorija, nema naziv). */
private const val STUDY_LABEL = "Učenje"

/**
 * Natpis sale izmeren i smešten u px plana (pre zuma), za crtanje i za držanje prstom; [dot] je tačka sale.
 * [topLeft] je u ravni natpisa: plan zarotiran oko [dot] nazad za rotaciju mape, pa je natpis na ekranu uspravan.
 */
private data class PlacedRoomLabel(val node: Node, val layout: TextLayoutResult, val topLeft: Offset, val dot: Offset) {
    /** Tačka plana [at] u ravni natpisa (mapa zarotirana za [rotationDeg]). */
    fun inLabelFrame(at: Offset, rotationDeg: Float): Offset = dot + (at - dot).rotated(rotationDeg)
}

/** Sale sa nazivom, toaleti (natpis "WC") i mesta za učenje na spratu [floor] zgrade [buildingId]. */
private fun BuildingGraph.roomsOn(buildingId: String, floor: Int): List<Node> =
    nodes.filter {
        it.buildingId == buildingId && it.floor == floor && it.type == NodeType.PROSTORIJA &&
            (it.name != null || it.amenity == AMENITY_TOALET || it.amenity == AMENITY_UCENJE)
    }

private fun Node.planLabel(building: IndoorBuilding): String =
    name?.let(building::label) ?: if (amenity == AMENITY_UCENJE) STUDY_LABEL else TOILET_LABEL

/**
 * Natpisi sala na planu veličine [size]. Natpis je deo plana (raste sa zumom, kao tekst na pravom planu) da bi
 * stao u sobu. [centered]: u sredini sobe (čvor sale je u sredini; teren 29.10.2026: "da budu u sredini prostorije,
 * vidljivije"); inače (režim za razvoj, graf na planu) na strani sobe dalje od hodnika, da ga ivica ka hodniku ne
 * preseca. Na zarotiranoj mapi ([rotationDeg]) natpis ostaje uspravan, na istoj strani sobe.
 */
private fun Density.placeRoomLabels(
    rooms: List<Node>,
    building: IndoorBuilding,
    size: Size,
    textMeasurer: TextMeasurer,
    labelStyle: TextStyle,
    rotationDeg: Float,
    centered: Boolean,
): List<PlacedRoomLabel> {
    val labelHeight = building.labelHeight
    val style = labelStyle.copy(fontSize = (size.height * labelHeight).toSp())
    val gap = size.height * labelHeight / 2
    return rooms.map { node ->
        val dot = Offset(node.x * size.width, node.y * size.height)
        val label = textMeasurer.measure(node.planLabel(building), style)
        val width = label.size.width.toFloat()
        val height = label.size.height.toFloat()
        // Gore ili dole na planu - na ekranu (u ravni natpisa) taj pravac je zarotiran sa mapom.
        val away = Offset(0f, if (node.y < 0.5f) -1f else 1f).rotated(rotationDeg)
        val center = if (centered) dot else dot + away * (gap + (abs(away.x) * width + abs(away.y) * height) / 2)
        PlacedRoomLabel(node, label, center - Offset(width / 2, height / 2), dot)
    }
}

/**
 * Natpisi sala ([rooms], naziv iz rasporeda) jednog sprata zgrade; uz [showGraph] (režim za razvoj) i ivice i čvorovi grafa -
 * običnom korisniku su samo šum preko plana.
 */
private fun DrawScope.drawGraph(
    graph: BuildingGraph,
    building: IndoorBuilding,
    floor: Int,
    rooms: List<Node>,
    showGraph: Boolean,
    edgeColor: Color,
    roomColor: Color,
    textMeasurer: TextMeasurer,
    labelStyle: TextStyle,
    k: Float,
    rotationDeg: Float,
) {
    fun Node.toOffset() = Offset(x * size.width, y * size.height)
    if (showGraph) {
        val nodes = graph.nodes.filter { it.buildingId == building.buildingId && it.floor == floor }.associateBy { it.id }
        for (edge in graph.edges) {
            val a = nodes[edge.fromId] ?: continue
            val b = nodes[edge.toId] ?: continue
            drawLine(edgeColor.copy(alpha = 0.35f), a.toOffset(), b.toOffset(), strokeWidth = 2.dp.toPx() * k)
        }
        for (node in nodes.values) {
            val center = node.toOffset()
            when (node.type) {
                NodeType.HODNIK, NodeType.VRATA -> drawCircle(edgeColor.copy(alpha = 0.5f), radius = 3.dp.toPx() * k, center = center)
                NodeType.PROSTORIJA -> drawCircle(roomColor, radius = ROOM_DOT_RADIUS.toPx() * k, center = center)
                NodeType.STEPENISTE, NodeType.LIFT, NodeType.ULAZ, NodeType.PROLAZ ->
                    drawCircle(edgeColor, radius = 5.dp.toPx() * k, center = center)
                NodeType.STAZA, NodeType.ZGRADA -> Unit // ne postoje na planu zgrade
            }
        }
    }
    for (label in placeRoomLabels(rooms, building, size, textMeasurer, labelStyle, rotationDeg, centered = !showGraph)) {
        rotate(-rotationDeg, pivot = label.dot) { drawText(label.layout, topLeft = label.topLeft) }
    }
}

/**
 * Deo rute na spratu [floor] zgrade [buildingId] kao debela linija (od pozicije, ako je
 * postavljena); delovi van zgrade i na drugim spratovima se preskaču. Odredište se obeležava ako
 * je na tom spratu. Ivica iz [bends] (krak do prolaza sa međupodesta) ide preko kraja kraka.
 */
private fun DrawScope.drawRoute(
    route: Route,
    bends: Map<Pair<String, String>, Offset>,
    stairLegs: Map<Pair<String, String>, List<List<PlanPoint>>>,
    nodeOf: (String) -> Node?,
    buildingId: String,
    floor: Int,
    position: Offset?,
    /** Sprat i slobodna PDR pozicija korisnika u ovoj zgradi - izbor bočnog kraka pri silasku ([nearestLegVariant]). */
    user: Pair<Int, Offset>?,
    color: Color,
    targetColor: Color,
    k: Float,
) {
    fun Node.isHere() = this.buildingId == buildingId && this.floor == floor
    fun Node.toOffset() = Offset(x * size.width, y * size.height)
    fun PlanPoint.toOffset() = Offset(x * size.width, y * size.height)
    val path = Path()
    var drawing = false
    var previous: Node? = null
    var last: Node? = null
    // Poslednja nacrtana tačka linije.
    var pen: Offset? = null
    fun moveTo(o: Offset) = path.moveTo(o.x, o.y).also { pen = o }
    fun lineTo(o: Offset) = path.lineTo(o.x, o.y).also { pen = o }
    // Krak do međupodesta je već nacrtan od tačke na njemu ([legFromPosition]) - ne crta se ponovo od čvora.
    var legDone = false
    val nodes = route.nodes
    // Tačka je na kraku ovog sprata, a ruta kreće od čvora stepeništa na drugom spratu (ka kome ide - [PdrLocator.routeStarts]):
    // čvor stepeništa na ovom spratu, od koga se crta krak. Teren 09.11.2026 popodne (AMF S1 sa −1 na P): "treba iscrtati liniju, sada
    // je nema" - na −1 se nije crtalo ništa dok je tačka bila na kraku.
    val lead = nodes.firstOrNull()?.takeIf { position != null && !it.isHere() }?.let { first ->
        stairLegs.keys.firstNotNullOfOrNull { (from, to) -> if (to != first.id) null else nodeOf(from)?.takeIf { it.isHere() } }
    }
    // Varijanta krakova (AMF S1: desni ili levi bočni krak) za svaku promenu sprata stepeništem, isto na oba sprata: pri silasku
    // krak bliži korisniku (ili prethodnom čvoru rute), pri penjanju bliži sledećem čvoru na višem spratu.
    val seq = listOfNotNull(lead) + nodes
    val variant = HashMap<Pair<String, String>, Int>()
    for (i in 0 until seq.size - 1) {
        val a = seq[i]
        val b = seq[i + 1]
        if (a.buildingId != buildingId || b.buildingId != buildingId || a.floor == b.floor) continue
        val (upper, lower) = if (a.floor > b.floor) a to b else b to a
        val highs = stairLegs[upper.id to lower.id]?.takeIf { it.size > 1 } ?: continue
        fun onUpper(node: Node?) = node?.takeIf { it.buildingId == buildingId && it.floor == upper.floor }?.toOffset()
        val ref = if (a.id == upper.id) {
            user?.takeIf { it.first == upper.floor }?.second?.let { Offset(it.x * size.width, it.y * size.height) } ?: onUpper(seq.getOrNull(i - 1))
        } else {
            onUpper(seq.getOrNull(i + 2))
        }
        val index = nearestLegVariant(highs.map { leg -> leg.map { it.toOffset() } }, ref, LEG_TIE_FRACTION, size.width)
        variant[a.id to b.id] = index
        variant[b.id to a.id] = index
    }
    fun legOf(from: String, to: String): List<PlanPoint>? =
        stairLegs[from to to]?.let { legs -> legs[(variant[from to to] ?: 0).coerceIn(legs.indices)] }
    // Prvi čvor se preskače: linija od pozicije ide krakom pravo do drugog ([legBackTo]).
    var skip = 0
    if (position != null) {
        val here = Offset(position.x * size.width, position.y * size.height)
        moveTo(here)
        drawing = true
        // Ruta kreće od čvora stepeništa iza tačke na traci kraka (račvanje AMF S1), a sledeći čvorovi su na traci između (bočna vrata
        // Čitaonice): od tačke trakom do poslednjeg od njih, ne do račvanja pa nazad.
        val first = nodes.getOrNull(0)
        if (first != null && first.isHere()) {
            val tolerance = ROUTE_ON_LEG_TOLERANCE.toPx()
            fun backTo(index: Int): List<Offset>? {
                val to = nodes.getOrNull(index)?.takeIf { it.isHere() } ?: return null
                return stairLegs.entries.firstNotNullOfOrNull { (key, legs) ->
                    if (key.first != first.id) null else legs.firstNotNullOfOrNull { leg ->
                        legBackTo(here, first.toOffset(), leg.map { it.toOffset() }, to.toOffset(), tolerance)
                    }
                }
            }
            var last = 0
            while (backTo(last + 1) != null) last++
            if (last > 0) {
                backTo(last)?.forEach(::lineTo)
                skip = last
            } else if (nodes.getOrNull(1)?.takeIf { it.isHere() }?.let { startsBehind(here, first.toOffset(), it.toOffset(), tolerance) } == true) {
                // Prvi čvor je iza tačke (na duži do drugog): linija od tačke pravo do drugog, ne nazad pa napred ([startsBehind]).
                skip = 1
            }
        } else if (first != null && lead != null) {
            legOf(lead.id, first.id)?.map { it.toOffset() }?.let { line ->
                (legFromPosition(here, lead.toOffset(), line) ?: (listOf(lead.toOffset()) + line)).forEach(::lineTo)
            }
        }
    }
    for ((i, node) in nodes.withIndex()) {
        if (i < skip) {
            last = node
            continue
        }
        val from = last
        last = node
        val next = nodes.getOrNull(i + 1)
        if (!node.isHere()) {
            // Napušta sprat stepeništem sa krakovima: linija još krakom do međupodesta ([stairLegs]).
            if (previous != null && !legDone) legOf(previous.id, node.id)?.forEach { lineTo(it.toOffset()) }
            // Napušta zgradu kroz prolaz: linija još malo preko vrata, pravcem dolaska do njih. Teren 13.11.2026 (AMF S1): linija ka
            // tremu za Kulu se završavala na ivici podesta - "treba nacrtati liniju koja vodi ili ka tremu, ili ka srednjem delu stepenica".
            if (previous != null && previous.type == NodeType.PROLAZ && node.buildingId != buildingId) {
                val gate = previous.toOffset()
                val before = nodes.getOrNull(i - 2)?.takeIf { it.isHere() }?.toOffset()
                val length = before?.let { (gate - it).getDistance() } ?: 0f
                if (before != null && length > 0f) lineTo(gate + (gate - before) * (EXIT_STUB.toPx() * k / length))
            }
            drawing = false
            legDone = false
            previous = null
            continue
        }
        val p = node.toOffset()
        if (drawing) {
            // Sledi krak, a linija je već na njegovoj liniji (traka ka bočnom kraku AMF S1 - pozicija ili vrata Čitaonice; čvor
            // promene sprata je račvanje iza): dalje krakom, ne nazad do čvora pa opet preko iste tačke.
            val leg = if (next != null && !next.isHere()) legOf(node.id, next.id) else null
            val down = next != null && next.floor < node.floor
            val ahead = pen?.let { at -> leg?.let { legAhead(at, p, it.map { q -> q.toOffset() }, down) } }
            if (ahead != null) {
                ahead.forEach(::lineTo)
                legDone = true
            } else {
                previous?.let { bends[it.id to node.id] }?.let { lineTo(Offset(it.x * size.width, it.y * size.height)) }
                // Iz vrata u sobu i iz sobe na vrata: upravno na zid, pa pod pravim uglom do sredine sobe ([roomDoorCorner]).
                val before = previous
                when {
                    node.type == NodeType.PROSTORIJA && before?.type == NodeType.VRATA ->
                        nodes.getOrNull(i - 2)?.takeIf { it.isHere() }?.let { roomDoorCorner(p, before.toOffset(), it.toOffset()) }?.let(::lineTo)
                    node.type == NodeType.VRATA && before?.type == NodeType.PROSTORIJA ->
                        next?.takeIf { it.isHere() }?.let { roomDoorCorner(before.toOffset(), p, it.toOffset()) }?.let(::lineTo)
                }
                lineTo(p)
            }
        } else {
            // Stiže na sprat stepeništem sa krakovima: linija od međupodesta niz/uz krak do čvora - ili samo do mesta na kraku
            // odakle se ide dalje (sledeći čvor je na liniji kraka), bez odlaska do čvora i nazad.
            val leg = from?.let { legOf(node.id, it.id) }
            val cut = if (leg != null && next != null && next.isHere()) {
                legFromPosition(next.toOffset(), p, leg.map { it.toOffset() })
            } else {
                null
            }
            when {
                cut != null -> cut.reversed().let { pts -> moveTo(pts.first()); pts.drop(1).forEach(::lineTo) }
                leg.isNullOrEmpty() -> moveTo(p)
                else -> {
                    val head = leg.reversed().map { it.toOffset() }
                    moveTo(head.first())
                    head.drop(1).forEach(::lineTo)
                    lineTo(p)
                }
            }
        }
        drawing = true
        previous = node
    }
    drawPath(path, color, style = Stroke(5.dp.toPx() * k, cap = StrokeCap.Round, join = StrokeJoin.Round))
    val target = route.nodes.last()
    if (target.isHere()) drawTargetMarker(target.toOffset(), color, targetColor, k)
}

/**
 * Gde ruta napušta sprat [floor] stepenicama ili liftom: oblačić sa spratom na kome se silazi sa
 * stepeništa/lifta ([label] od, do). Isto i na spratu kroz koji ruta samo prolazi. Na zarotiranoj mapi
 * ([rotationDeg]) oblačić ostaje uspravan, iznad tačke.
 */
private fun DrawScope.drawFloorChanges(
    route: Route,
    buildingId: String,
    floor: Int,
    color: Color,
    textMeasurer: TextMeasurer,
    style: TextStyle,
    k: Float,
    rotationDeg: Float,
    label: (from: Int, to: Int) -> String,
) {
    val nodes = route.nodes
    for (i in 0 until nodes.size - 1) {
        val here = nodes[i]
        if (here.buildingId != buildingId || here.floor != floor || nodes[i + 1].floor == floor) continue
        // Kraj vertikalnog dela: dok se sprat menja istim stepeništem/liftom.
        var j = i + 1
        while (j + 1 < nodes.size && nodes[j + 1].buildingId == buildingId && nodes[j + 1].floor != nodes[j].floor) j++
        if (nodes[j].buildingId != buildingId) continue
        drawFloorBubble(
            Offset(here.x * size.width, here.y * size.height), label(floor, nodes[j].floor), color, textMeasurer, style, k, rotationDeg,
        )
    }
}

/**
 * Oblačić iznad tačke [center] (uspravan i na zarotiranoj mapi): popunjen bojom [color] (promena sprata na ruti), ili samo okvir
 * ([filled] = false - upareni lift / stepenište pored, [com.example.ftnnavigation.campus.RouteStep.alternative]).
 */
private fun DrawScope.drawFloorBubble(
    center: Offset,
    label: String,
    color: Color,
    textMeasurer: TextMeasurer,
    style: TextStyle,
    k: Float,
    rotationDeg: Float,
    filled: Boolean = true,
) {
    val text = textMeasurer.measure(label, style.copy(fontSize = (style.fontSize.toPx() * k).toSp()))
    val pad = 6.dp.toPx() * k
    val topLeft = center + Offset(-text.size.width / 2f - pad, -text.size.height - 2 * pad - 14.dp.toPx() * k)
    val bubble = Size(text.size.width + 2 * pad, text.size.height + 2 * pad)
    val corner = CornerRadius(8.dp.toPx() * k)
    rotate(-rotationDeg, pivot = center) {
        if (filled) {
            drawRoundRect(color, topLeft = topLeft, size = bubble, cornerRadius = corner)
        } else {
            drawRoundRect(Color.White, topLeft = topLeft, size = bubble, cornerRadius = corner)
            drawRoundRect(color, topLeft = topLeft, size = bubble, cornerRadius = corner, style = Stroke(1.5.dp.toPx() * k))
        }
        drawText(text, topLeft = topLeft + Offset(pad, pad))
    }
    if (!filled) drawCircle(color, radius = 3.dp.toPx() * k, center = center)
}

/** Odredište: prsten u boji rute sa tačkom u sredini. */
internal fun DrawScope.drawTargetMarker(center: Offset, color: Color, targetColor: Color, k: Float) {
    drawCircle(color, radius = 10.dp.toPx() * k, center = center)
    drawCircle(Color.White, radius = 7.dp.toPx() * k, center = center)
    drawCircle(targetColor, radius = 5.dp.toPx() * k, center = center)
}

/** Plava tačka sa konusom smera. 0° = gore na planu (poravnanje plana sa severom je TODO). */
internal fun DrawScope.drawUserMarker(center: Offset, headingDeg: Float, color: Color, k: Float) {
    val coneRadius = 36.dp.toPx() * k
    drawArc(
        color = color.copy(alpha = 0.25f),
        startAngle = headingDeg - 90f - 30f,
        sweepAngle = 60f,
        useCenter = true,
        topLeft = center - Offset(coneRadius, coneRadius),
        size = Size(coneRadius * 2, coneRadius * 2),
    )
    drawCircle(Color.White, radius = 10.dp.toPx() * k, center = center)
    drawCircle(color, radius = 7.dp.toPx() * k, center = center)
    drawCircle(
        color.copy(alpha = 0.4f),
        radius = 10.dp.toPx() * k,
        center = center,
        style = Stroke(1.dp.toPx() * k),
    )
}

/**
 * Odredište i procena rute u donjem panelu (ne pokriva mapu): naziv, sledeći manevar uputstva ([nextStep], istaknut - "Za ~10 m:
 * Skreni levo"), pa u jednom redu trajanje, dužina i zgrada · sprat sale. Ispod samo ono što menja rutu: sala nije ucrtana (ruta do zgrade), podešavanje sprata nije moguće, pauza u planu dana. Dodir
 * menja odredište ([onChange]), "Uputstvo" otvara uputstvo korak po korak. Odakle ruta kreće piše samo kad nije od korisnika
 * (glavni ulaz, plan dana) - u [developerMode] uvek, uz gužvu.
 */
@Composable
private fun RouteCard(
    destination: String,
    target: RouteTarget?,
    route: Route?,
    nextStep: String?,
    routeStart: RouteStart,
    plan: ShownPlan?,
    onPlanStep: (Int) -> Unit,
    floorChange: FloorChange,
    crowdPercent: Int?,
    developerMode: Boolean,
    onChange: () -> Unit,
    onShowSteps: () -> Unit,
    onClear: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            if (plan != null) PlanHeader(plan, onPlanStep)
            Row(
                Modifier
                    .clickable(onClickLabel = stringResource(R.string.route_change_destination), onClick = onChange)
                    .padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_place), contentDescription = null, tint = colors.primary, modifier = Modifier.size(22.dp))
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(destination, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (route != null && nextStep != null) {
                        Text(
                            nextStep,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.primary,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                    val leg = plan?.leg
                    val details = when {
                        route == null && leg != null -> planNoRouteText(leg)
                        route == null -> stringResource(R.string.route_not_on_map)
                        else -> {
                            val building = target?.building?.name
                            // Sala u zgradi sa spratovima: i sprat. Ako sala nije ucrtana, to piše ispod.
                            val where = when {
                                building == null || building == destination || target.approximate -> null
                                indoorBuilding(target.node.buildingId) != null ->
                                    stringResource(R.string.building_with_floor, building, floorName(target.node.floor))
                                else -> building
                            }
                            val from = when {
                                leg != null -> planFromText(leg)
                                routeStart == RouteStart.ENTRANCE -> stringResource(R.string.route_from_entrance)
                                !developerMode -> null
                                routeStart == RouteStart.PDR -> stringResource(R.string.route_from_position)
                                else -> stringResource(R.string.route_from_gps)
                            }
                            listOfNotNull(stringResource(R.string.route_summary, route.minutes, route.lengthM.toInt()), where, from)
                                .joinToString(" · ")
                        }
                    }
                    RouteCardLine(details, colors.onSurfaceVariant)
                    if (route != null && target?.approximate == true) {
                        target.building?.name?.let { RouteCardLine(stringResource(R.string.route_to_building, it), colors.primary) }
                    }
                    // Podešavanje "Bez stepenica" / "Bez lifta" na ovoj ruti nije moguće.
                    if (route?.fallback == true) {
                        RouteCardLine(
                            stringResource(
                                if (floorChange == FloorChange.BEZ_LIFTA) R.string.route_fallback_lift else R.string.route_fallback_stairs,
                            ),
                            colors.error,
                        )
                    }
                    // Plan dana: pauza pred stavkom (ili do kad se kreće); gužva "sada" tu ne važi - ruta je za vreme dolaska.
                    leg?.let { planTimingText(it) }?.let { timing ->
                        RouteCardLine(timing.replaceFirstChar { it.uppercase() }, if (leg.tooTight) colors.error else colors.onSurfaceVariant)
                    }
                    if (developerMode && route != null && crowdPercent != null && plan == null) {
                        RouteCardLine(stringResource(R.string.route_crowd, crowdPercent), colors.onSurfaceVariant)
                    }
                }
                if (route != null) {
                    TextButton(onClick = onShowSteps, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(stringResource(R.string.route_steps_title))
                    }
                }
                IconButton(onClick = onClear) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.route_clear))
                }
            }
        }
    }
}

@Composable
private fun RouteCardLine(text: String, color: Color) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

/** Gornji red kartice rute u planu dana: ‹ "Plan dana · 2/3" › (strelice samo gde postoji prethodna/sledeća ruta). */
@Composable
private fun PlanHeader(plan: ShownPlan, onStep: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { onStep(-1) }, enabled = plan.index > 0) {
            Icon(painterResource(R.drawable.ic_chevron_left), contentDescription = stringResource(R.string.day_plan_previous))
        }
        Text(
            stringResource(R.string.day_plan_position, plan.index + 1, plan.legs.size),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { onStep(1) }, enabled = plan.index < plan.legs.lastIndex) {
            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = stringResource(R.string.day_plan_next))
        }
    }
}

/**
 * Izbor odredišta: zgrade FTN-a, studentske službe i sale, sa pretragom po nazivu
 * ([searchDestinations]); sale i po zgradi ([roomBuildings]: sala -> naziv i oznaka zgrade). Uz salu drugi red
 * "Zgrada · sprat" ([roomNodes]: sala -> čvor). Bez upita na vrhu [favorites] i [recents] ([quickDestinations]);
 * zvezdica uz svaku stavku ([onToggleFavorite]). Koristi ga i izmena događaja (mesto događaja) - tada [noneLabel]
 * dodaje stavku bez mesta ([onSelect] null).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DestinationSheet(
    buildings: List<String>,
    services: List<String>,
    rooms: List<String>,
    roomBuildings: Map<String, List<String>>,
    roomNodes: Map<String, Node>,
    favorites: List<String>,
    recents: List<String>,
    onToggleFavorite: (String) -> Unit,
    selected: String?,
    onSelect: (String?) -> Unit,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.route_destinations_title),
    noneLabel: String? = null,
    /** false - bez zvezdice uz stavke (izbor prostorije za "Ovde sam" nije izbor odredišta). */
    showFavorites: Boolean = true,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val (quickFavorites, quickRecents) = remember(favorites, recents, buildings, services, rooms) {
        quickDestinations(favorites, recents, (buildings + services + rooms).toSet())
    }
    val quick = if (query.isBlank()) {
        listOf(R.string.route_destinations_favorites to quickFavorites, R.string.route_destinations_recent to quickRecents)
    } else {
        emptyList()
    }
    val sections = quick + listOf(
        R.string.route_destinations_buildings to searchDestinations(buildings, query),
        R.string.route_destinations_services to searchDestinations(services, query),
        R.string.route_destinations_rooms to searchDestinations(rooms, query) { roomBuildings[it].orEmpty() },
    )
    val focusManager = LocalFocusManager.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        // Puna visina, da se prozor ne skuplja dok se kuca (lista se skraćuje).
        Column(Modifier.fillMaxHeight().navigationBarsPadding().imePadding()) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp),
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.route_destinations_search)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.route_destinations_search_clear),
                            )
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 4.dp),
            )
            LazyColumn(Modifier.weight(1f)) {
                if (noneLabel != null && query.isBlank()) {
                    item {
                        DestinationItem(
                            noneLabel, location = null, isSelected = selected == null, isFavorite = null,
                            onClick = { onSelect(null) }, onToggleFavorite = {},
                        )
                    }
                }
                for ((header, names) in sections) {
                    if (names.isEmpty()) continue
                    item(key = header) { SheetSectionHeader(stringResource(header)) }
                    items(names) { name ->
                        val location = roomNodes[name]?.let { node ->
                            indoorBuilding(node.buildingId)?.let { stringResource(it.locationRes(), floorName(node.floor)) }
                        }
                        DestinationItem(
                            destinationLabel(name), location, isSelected = name == selected,
                            isFavorite = (name in favorites).takeIf { showFavorites },
                            onClick = { onSelect(name) }, onToggleFavorite = { onToggleFavorite(name) },
                        )
                    }
                }
                if (sections.all { it.second.isEmpty() }) {
                    item {
                        Text(
                            stringResource(R.string.route_destinations_no_results, query.trim()),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetSectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 24.dp).padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun DestinationItem(
    name: String,
    location: String?,
    isSelected: Boolean,
    /** null - stavka ne može u omiljena ("Bez mesta"). */
    isFavorite: Boolean?,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    ListItem(
        trailingContent = isFavorite?.let { { FavoriteButton(it, onToggleFavorite) } },
        headlineContent = { Text(name) },
        // Zgrada i sprat sale: sitnije i bleđe od naziva (kao u slobodnim prostorijama i najbližem mestu).
        supportingContent = location?.let {
            {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        leadingContent = {
            Icon(
                painterResource(R.drawable.ic_place),
                contentDescription = null,
                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        ),
        modifier = Modifier.padding(horizontal = 8.dp).clickable(onClick = onClick),
    )
}

/** Zvezdica: dodaje u omiljena ili izbacuje iz njih (izbor odredišta, pop-up sale i zgrade). */
@Composable
internal fun FavoriteButton(isFavorite: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(
            painterResource(if (isFavorite) R.drawable.ic_star else R.drawable.ic_star_border),
            contentDescription = stringResource(if (isFavorite) R.string.favorite_remove else R.string.favorite_add),
            tint = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@StringRes
internal fun MapMode.labelRes(): Int = when (this) {
    MapMode.KAMPUS -> R.string.map_mode_campus
    MapMode.NB -> R.string.map_mode_building
    MapMode.AMF -> R.string.map_mode_amf
    MapMode.KULA -> R.string.map_mode_kula
    MapMode.NTP -> R.string.map_mode_ntp
    MapMode.F -> R.string.map_mode_f
    MapMode.MI -> R.string.map_mode_mi
    MapMode.ITC -> R.string.map_mode_itc
    MapMode.DGG -> R.string.map_mode_dgg
}

/**
 * Prekidač prikaza Mape: kampus (spolja) ili plan zgrade. Prikazani su kampus, zgrada u kojoj je korisnik po
 * GPS-u ([here], sa oznakom lokacije) i prikazana zgrada; ostale su u meniju "…" ([shownModes]).
 */
@Composable
private fun MapModeSelector(mode: MapMode, here: CampusBuilding?, onModeChange: (MapMode) -> Unit) {
    val shown = shownModes(mode, here)
    val hidden = MapMode.entries - shown.toSet()
    val count = shown.size + if (hidden.isEmpty()) 0 else 1
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        shown.forEachIndexed { index, option ->
            val isHere = here != null && option.building?.buildingId == here.id
            SegmentedButton(
                selected = mode == option,
                onClick = { onModeChange(option) },
                shape = SegmentedButtonDefaults.itemShape(index, count),
                // Do pet izbora: bez kvačice, da natpisi stanu; zgrada u kojoj je korisnik ima oznaku.
                icon = {
                    if (isHere) {
                        Icon(
                            painterResource(R.drawable.ic_my_location),
                            contentDescription = stringResource(R.string.map_mode_here),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                },
            ) {
                Text(stringResource(option.labelRes()), maxLines = 1, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (hidden.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            val moreDescription = stringResource(R.string.map_mode_more_description)
            SegmentedButton(
                selected = false,
                onClick = { expanded = true },
                shape = SegmentedButtonDefaults.itemShape(count - 1, count),
                icon = {},
            ) {
                // Meni je u dugmetu da bi se otvorio ispod njega.
                Box {
                    Text(
                        stringResource(R.string.map_mode_more),
                        maxLines = 1,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.semantics { contentDescription = moreDescription },
                    )
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        for (option in hidden) {
                            DropdownMenuItem(
                                text = { Text(stringResource(option.labelRes())) },
                                onClick = {
                                    expanded = false
                                    onModeChange(option)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Širina birača sprata sa marginom (40 dp dugme + 2 x 4 dp + 12 dp). */
private val FLOOR_SELECTOR_SPACE = 60.dp

/**
 * Izbor sprata (odozgo V ... I, P, -1). Spratovi kroz koje prolazi ruta imaju tačku, da se vidi gde
 * ruta nastavlja.
 */
@Composable
private fun FloorSelector(
    floors: IntRange,
    selected: Int,
    routeFloors: Set<Int>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.large, shadowElevation = 3.dp, modifier = modifier) {
        // Kula ima 10 nivoa - birač se pomera ako ne stane.
        Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            for (floor in floors.reversed()) {
                val isSelected = floor == selected
                val name = floorName(floor)
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) colors.primary else Color.Transparent)
                        .clickable(onClickLabel = stringResource(R.string.floor_select, name)) { onSelect(floor) }
                        .semantics { contentDescription = name },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (floor == 0) stringResource(R.string.floor_ground_short) else floor.toString(),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isSelected) colors.onPrimary else colors.onSurface,
                    )
                    if (floor in routeFloors) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 4.dp)
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(if (isSelected) colors.onPrimary else colors.primary),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HintBanner(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/**
 * Donji panel Mape: odredište ili ruta ([destination] - dugme za izbor ili kartica rute), "Ovde sam" i Start/Stop. U
 * [developerMode] i brojači PDR-a (koraci, smer, odstupanje telefona, pređeno) i Reset.
 */
@Composable
private fun ControlPanel(
    state: PocUiState,
    developerMode: Boolean,
    canPickPosition: Boolean,
    canStartTracking: Boolean,
    onPickStartToggle: () -> Unit,
    onTrackingToggle: () -> Unit,
    onReset: () -> Unit,
    destination: @Composable () -> Unit,
) {
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (developerMode) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    StatItem(stringResource(R.string.poc_stat_steps), state.steps.toString())
                    StatItem(
                        stringResource(R.string.poc_stat_heading),
                        stringResource(R.string.poc_heading_value, state.headingDeg.toInt()),
                    )
                    StatItem(
                        stringResource(R.string.poc_stat_phone_offset),
                        state.phoneOffsetDeg?.let { stringResource(R.string.poc_phone_offset_value, it.roundToInt()) }
                            ?: stringResource(R.string.poc_phone_offset_settling),
                    )
                    StatItem(
                        stringResource(R.string.poc_stat_distance),
                        stringResource(R.string.poc_distance_value, state.distanceM),
                    )
                }
            }
            destination()
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // "Ovde sam" radi i za vreme praćenja (rekalibracija).
                OutlinedButton(
                    onClick = onPickStartToggle,
                    enabled = canPickPosition,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(
                            if (state.isPickingStart) R.string.poc_cancel else R.string.poc_set_position,
                        ),
                    )
                }
                Button(
                    onClick = onTrackingToggle,
                    enabled = (state.isTracking || canStartTracking) && !state.isPickingStart,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(if (state.isTracking) R.string.poc_stop else R.string.poc_start))
                }
                if (developerMode) {
                    TextButton(onClick = onReset) {
                        Text(stringResource(R.string.poc_reset))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.headlineSmall)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PocScreenPreview() {
    FTNNavigationTheme {
        PocScreen(
            state = PocUiState(
                rawPosition = Offset(0.3f, 0.5f),
                headingDeg = 90f,
                steps = 42,
                isTracking = true,
            ),
            campus = null,
            graph = null,
            mode = MapMode.NB,
            floor = 0,
            gps = null,
            currentBuilding = null,
            destination = "NTP-307",
            target = null,
            route = null,
            routeStart = RouteStart.PDR,
            canStartTracking = true,
            roomSchedule = null,
            autoRotateMap = false,
            onModeChange = {},
            onFloorChange = {},
            onDestinationChange = {},
            onPickStartToggle = {},
            onMapTap = {},
            onTrackingToggle = {},
            onReset = {},
            onSnapToggle = {},
            onHeadingCorrectionToggle = {},
            onShowPlace = {},
        )
    }
}
