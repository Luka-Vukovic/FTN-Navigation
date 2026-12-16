package com.example.ftnnavigation.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.ftnnavigation.R
import com.example.ftnnavigation.departure.DepartureScheduler
import com.example.ftnnavigation.settings.SettingsScreen
import com.example.ftnnavigation.events.EventEditScreen
import com.example.ftnnavigation.home.HomeScreen
import com.example.ftnnavigation.onboarding.OnboardingScreen
import com.example.ftnnavigation.campus.PlaceKind
import com.example.ftnnavigation.poc.DayPlanSheet
import com.example.ftnnavigation.poc.FreeRoomsSheet
import com.example.ftnnavigation.poc.LevelDialog
import com.example.ftnnavigation.poc.LiftDialog
import com.example.ftnnavigation.poc.NearestPlaceSheet
import com.example.ftnnavigation.poc.PocRoute
import com.example.ftnnavigation.poc.PocViewModel
import com.example.ftnnavigation.schedule.RoomSchedule
import com.example.ftnnavigation.schedule.ScheduleScreen
import com.example.ftnnavigation.schedule.ScheduleSelection
import com.example.ftnnavigation.schedule.ScheduleViewModel
import com.example.ftnnavigation.schedule.rememberNow
import com.example.ftnnavigation.schedule.selectionSummary
import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable data object HomeRoute
@Serializable data object MapRoute
@Serializable data object ScheduleRoute
@Serializable data object SettingsRoute

/** Izmena događaja [eventId], ili novi događaj (eventId 0) za dan [date] (ISO). */
@Serializable data class EventEditRoute(val eventId: Long = 0, val date: String? = null)

/** Tabovi donje navigacione trake, redom kojim se prikazuju. */
private enum class TopLevelDestination(
    val route: Any,
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
) {
    HOME(HomeRoute, R.string.nav_home, R.drawable.ic_home),
    MAP(MapRoute, R.string.nav_map, R.drawable.ic_map),
    SCHEDULE(ScheduleRoute, R.string.nav_schedule, R.drawable.ic_calendar),
}

/**
 * Prelazak na tab: back stack ostaje [Početna, tab] (nazad uvek vodi na Početnu),
 * a stanje napuštenog taba se čuva i vraća pri povratku.
 */
private fun NavController.navigateToTopLevel(route: Any) = navigate(route) {
    popUpTo(graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

/**
 * Koren aplikacije: donja navigaciona traka + NavHost sa ekranima. [routeRequest]: mesto iz obaveštenja "kreni" - Mapa sa
 * rutom do njega (kao "Prikaži rutu" na Početnoj); [onRouteRequestHandled] kad je prikazana.
 */
@Composable
fun FtnApp(routeRequest: String? = null, onRouteRequestHandled: () -> Unit = {}) {
    val navController = rememberNavController()
    // Vezani za aktivnost (poziv je van NavHost-a): raspored dele Početna i Raspored,
    // a mapu (graf, odredište) Početna i Mapa.
    val scheduleViewModel: ScheduleViewModel = viewModel()
    val mapViewModel: PocViewModel = viewModel()
    val currentDestination = navController.currentBackStackEntryAsState().value?.destination

    // Prvo pokretanje: izbor rasporeda pre svega ostalog (i pre pitanja za obaveštenja).
    if (scheduleViewModel.needsOnboarding) {
        OnboardingScreen(
            data = scheduleViewModel.data,
            onSave = scheduleViewModel::select,
            onSkip = scheduleViewModel::skipOnboarding,
        )
        return
    }
    DepartureNotificationsEffect(scheduleViewModel.selection)
    // Dodir na obaveštenje "kreni": čeka se graf (pri hladnom pokretanju se učitava), da bi Mapa odmah pokazala plan i rutu.
    val graphLoaded = mapViewModel.graph != null
    LaunchedEffect(routeRequest, graphLoaded) {
        val place = routeRequest ?: return@LaunchedEffect
        if (!graphLoaded) return@LaunchedEffect
        mapViewModel.selectDestination(place)
        navController.navigateToTopLevel(MapRoute)
        onRouteRequestHandled()
    }
    // Zauzetost sala po svim rasporedima: pop-up sale na Mapi i slobodne prostorije na Početnoj.
    val scheduleData = scheduleViewModel.data
    val calendar = scheduleViewModel.calendar
    val roomSchedule = remember(scheduleData, calendar) {
        if (scheduleData != null && calendar != null) RoomSchedule(scheduleData, calendar) else null
    }
    // Gužva u ruti (Mapa, Početna) se procenjuje iz istih rasporeda.
    LaunchedEffect(roomSchedule) { mapViewModel.updateRoomSchedule(roomSchedule) }
    // Plan dana (sa Početne, za dan sledeće stavke): dan kao broj dana (LocalDate nije Saveable); null - zatvoren.
    // Na Rasporedu ga nema - korisnik: "ne donosi suviše novih informacija koje se ne vide već na samom rasporedu".
    var planDay by rememberSaveable { mutableStateOf<Long?>(null) }
    val showDayPlan = { date: LocalDate -> planDay = date.toEpochDay() }.takeIf { mapViewModel.graph != null }

    Scaffold(
        // Svaki ekran ima svoju gornju traku koja sama rešava status bar,
        // pa ovde ostaje samo prostor za donju traku.
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            // Podekrani (Podešavanja, izmena događaja) su bez donje trake - nazad vraća odakle se došlo.
            val isSubscreen = currentDestination?.run { hasRoute(SettingsRoute::class) || hasRoute(EventEditRoute::class) } == true
            if (!isSubscreen) {
                NavigationBar {
                    // Podrazumevano je izabrani natpis u `secondary` (cijan), što na svetloj podlozi slabo čita.
                    val itemColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = MaterialTheme.colorScheme.primary,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                    )
                    TopLevelDestination.entries.forEach { destination ->
                        NavigationBarItem(
                            colors = itemColors,
                            selected = currentDestination?.hierarchy?.any { it.hasRoute(destination.route::class) } == true,
                            onClick = { navController.navigateToTopLevel(destination.route) },
                            icon = { Icon(painterResource(destination.icon), contentDescription = null) },
                            label = { Text(stringResource(destination.label)) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = HomeRoute,
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            composable<HomeRoute> {
                val now by rememberNow()
                val timetable = scheduleViewModel.selectedTimetable
                val agenda = scheduleViewModel.agenda
                val upcoming = agenda.next(now)
                var showFreeRooms by rememberSaveable { mutableStateOf(false) }
                var nearbyKind by rememberSaveable { mutableStateOf<PlaceKind?>(null) }
                HomeScreen(
                    scheduleSummary = timetable?.let { selectionSummary(it, scheduleViewModel.selection?.group) },
                    upcoming = upcoming,
                    now = now,
                    nextLocation = upcoming?.place?.let { mapViewModel.locationOf(it) },
                    departure = upcoming?.let { mapViewModel.departureFor(it, agenda.on(it.date)) },
                    onOpenSchedule = { navController.navigateToTopLevel(ScheduleRoute) },
                    onOpenMap = { navController.navigateToTopLevel(MapRoute) },
                    onShowRoute = {
                        mapViewModel.selectDestination(upcoming?.place)
                        navController.navigateToTopLevel(MapRoute)
                    },
                    onOpenSettings = { navController.navigate(SettingsRoute) },
                    onOpenFreeRooms = { showFreeRooms = true }.takeIf { roomSchedule != null && mapViewModel.graph != null },
                    onOpenNearby = { kind: PlaceKind -> nearbyKind = kind }.takeIf { mapViewModel.graph != null && mapViewModel.campus != null },
                    onShowDayPlan = upcoming?.let { item -> showDayPlan?.let { { it(item.date) } } },
                )
                val graph = mapViewModel.graph
                val campus = mapViewModel.campus
                val kind = nearbyKind
                if (kind != null && graph != null && campus != null) {
                    NearestPlaceSheet(
                        kind = kind,
                        graph = graph,
                        campus = campus,
                        routeStart = mapViewModel.routeStart,
                        routesTo = mapViewModel::routesTo,
                        onRoute = { node, label ->
                            nearbyKind = null
                            mapViewModel.selectPlace(node, label)
                            navController.navigateToTopLevel(MapRoute)
                        },
                        onDismiss = { nearbyKind = null },
                    )
                }
                if (showFreeRooms && roomSchedule != null && graph != null) {
                    FreeRoomsSheet(
                        graph = graph,
                        schedule = roomSchedule,
                        hereBuildingId = mapViewModel.hereBuildingId,
                        routesTo = mapViewModel::routesTo,
                        onRoute = {
                            showFreeRooms = false
                            mapViewModel.selectDestination(it)
                            navController.navigateToTopLevel(MapRoute)
                        },
                        onDismiss = { showFreeRooms = false },
                    )
                }
            }
            composable<MapRoute> { PocRoute(mapViewModel, roomSchedule) }
            composable<ScheduleRoute> {
                ScheduleScreen(
                    scheduleViewModel,
                    onAddEvent = { navController.navigate(EventEditRoute(date = it.toString())) },
                    onEditEvent = { navController.navigate(EventEditRoute(eventId = it)) },
                )
            }
            composable<SettingsRoute> {
                SettingsScreen(
                    autoRotateMap = mapViewModel.autoRotateMap,
                    onAutoRotateMapChange = mapViewModel::updateAutoRotateMap,
                    stepLengthM = mapViewModel.stepLengthM,
                    onStepLengthChange = mapViewModel::updateStepLength,
                    floorChange = mapViewModel.floorChange,
                    onFloorChangeChange = mapViewModel::updateFloorChange,
                    crowdRouting = mapViewModel.crowdRouting,
                    onCrowdRoutingChange = mapViewModel::updateCrowdRouting,
                    developerMode = mapViewModel.developerMode,
                    onDeveloperModeChange = mapViewModel::updateDeveloperMode,
                    onBack = { navController.popBackStack() },
                )
            }
            composable<EventEditRoute> { entry ->
                val route = entry.toRoute<EventEditRoute>()
                val event = scheduleViewModel.event(route.eventId)
                val date = event?.localDate ?: route.date?.let(LocalDate::parse) ?: LocalDate.now()
                EventEditScreen(
                    event = event,
                    initialDate = date,
                    defaultUntil = scheduleViewModel.semesterEnd(date) ?: date.plusMonths(3),
                    places = mapViewModel.placeOptions,
                    onSave = {
                        scheduleViewModel.saveEvent(it)
                        navController.popBackStack()
                    },
                    onDelete = {
                        scheduleViewModel.deleteEvent(it)
                        navController.popBackStack()
                    },
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }
    planDay?.let { day ->
        val date = LocalDate.ofEpochDay(day)
        val agenda = scheduleViewModel.agenda
        val legs = remember(date, agenda, mapViewModel.graph) { mapViewModel.dayPlan(agenda.on(date)) }
        DayPlanSheet(
            date = date,
            legs = legs,
            onShow = { index ->
                planDay = null
                mapViewModel.showPlan(date, legs, index)
                navController.navigateToTopLevel(MapRoute)
            },
            onDismiss = { planDay = null },
        )
    }
    // Pitanje za lift iskače na bilo kom ekranu - praćenje radi i kad Mapa nije na ekranu.
    mapViewModel.state.liftPrompt?.let { prompt ->
        LiftDialog(prompt = prompt, onSelect = mapViewModel::selectLiftFloor, onDismiss = mapViewModel::dismissLift)
    }
    // Isto i pitanje za nivo posle prolaza na međupodest (AMF S1 iz trema).
    mapViewModel.state.levelPrompt?.let { prompt ->
        LevelDialog(prompt = prompt, onSelect = mapViewModel::selectLevel, onDismiss = mapViewModel::dismissLevel)
    }
}

/**
 * Obaveštenje "kreni na čas": dozvola se traži pri prvom pokretanju, a alarm se zakazuje
 * iznova pri svakom pokretanju i promeni izbora rasporeda (force stop briše alarme).
 */
@Composable
private fun DepartureNotificationsEffect(selection: ScheduleSelection?) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LaunchedEffect(selection) {
        DepartureScheduler.reschedule(context)
    }
}

