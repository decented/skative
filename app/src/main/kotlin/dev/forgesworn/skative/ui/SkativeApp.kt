package dev.forgesworn.skative.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.activity.compose.BackHandler
import dev.forgesworn.skative.ui.common.RetainedContent
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backpack
import androidx.compose.material.icons.filled.DynamicFeed
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import dev.forgesworn.skative.core.TutorialSettings
import dev.forgesworn.skative.core.opensInApp
import dev.forgesworn.skative.ui.trick.LocalOpenTutorial
import dev.forgesworn.skative.ui.trick.LocalOpenUploadedTutorial
import dev.forgesworn.skative.ui.trick.LocalDownloadUploadedTutorial
import dev.forgesworn.skative.ui.trick.openTutorialInYouTube
import androidx.navigation.compose.composable
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NamedNavArgument
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.OnboardingPreferences
import dev.forgesworn.skative.data.SkativeContainer
import androidx.navigation.NavType
import androidx.navigation.navArgument
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.route
import dev.forgesworn.skative.ui.player.PlayerScreen
import dev.forgesworn.skative.ui.player.ClipOrigin
import dev.forgesworn.skative.ui.home.BagReturn
import dev.forgesworn.skative.ui.events.AddEventScreen
import dev.forgesworn.skative.ui.events.EventDetailScreen
import dev.forgesworn.skative.ui.friends.FriendDetailScreen
import dev.forgesworn.skative.ui.friends.FriendsScreen
import dev.forgesworn.skative.ui.game.GameScreen
import dev.forgesworn.skative.ui.game.LiveMoveScreen
import dev.forgesworn.skative.ui.friends.ScanFriendScreen
import dev.forgesworn.skative.ui.common.PendingSendsLine
import dev.forgesworn.skative.ui.identity.IdentityScreen
import dev.forgesworn.skative.ui.identity.openMySignet
import dev.forgesworn.skative.ui.vouch.WitnessClaimScreen
import dev.forgesworn.skative.ui.vouch.WitnessPickerScreen
import dev.forgesworn.skative.ui.import.AddClipScreen
import dev.forgesworn.skative.ui.line.AddLineScreen
import dev.forgesworn.skative.ui.line.LineScreen
import dev.forgesworn.skative.ui.train.AddTrainScreen
import dev.forgesworn.skative.ui.train.TrainScreen
import dev.forgesworn.skative.ui.home.HomeScreen
import dev.forgesworn.skative.ui.home.LoggedOutHome
import dev.forgesworn.skative.ui.identity.LoginGateHost
import dev.forgesworn.skative.ui.nav.BottomNavItems
import dev.forgesworn.skative.ui.nav.GatedTabs
import dev.forgesworn.skative.ui.feed.FeedScreen
import dev.forgesworn.skative.ui.player.PlayerReturn
import dev.forgesworn.skative.ui.nav.SkativeDestinations
import dev.forgesworn.skative.ui.nav.friendsBadge
import dev.forgesworn.skative.ui.nav.navigateOnce
import dev.forgesworn.skative.ui.nav.navigateOnceStacked
import dev.forgesworn.skative.ui.onboarding.OnboardingScreen
import dev.forgesworn.skative.ui.onboarding.SkateHandleScreen
import dev.forgesworn.skative.ui.roll.RollScreen
import dev.forgesworn.skative.ui.roll.ToSortScreen
import dev.forgesworn.skative.ui.onboarding.VisibilityExplainerScreen
import dev.forgesworn.skative.ui.search.SearchScreen
import dev.forgesworn.skative.ui.settings.SettingsScreen
import dev.forgesworn.skative.ui.spots.ClaimSpotScreen
import dev.forgesworn.skative.ui.spots.SpotDetailScreen
import dev.forgesworn.skative.ui.spots.SpotEditScreen
import dev.forgesworn.skative.ui.spots.SpotsScreen
import dev.forgesworn.skative.ui.support.SupportScreen
import dev.forgesworn.skative.ui.timeline.TimelineScreen
import dev.forgesworn.skative.ui.trick.TrickScreen
import dev.forgesworn.skative.ui.tricks.TricksScreen
import dev.forgesworn.skative.identity.lookupProfileForHandle
import dev.forgesworn.skative.identity.suggestedSkateHandle
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.NostrEvent
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@Composable
fun SkativeApp(preferences: OnboardingPreferences, versionName: String) {
    val onboardingComplete by preferences.onboardingComplete.collectAsState(initial = null)
    val visibilityExplainerShown by preferences.visibilityExplainerShown.collectAsState(initial = null)
    val enabledSports by preferences.enabledSports.collectAsState(initial = emptySet())
    val scope = rememberCoroutineScope()
    val application = LocalContext.current.applicationContext as android.app.Application
    val container = remember { SkativeContainer.get(application) }
    val activePubkey by container.signers.activePubkey.collectAsState()

    // A new login confirms its skate handle after the sport pick. Prefill
    // from the identity's public profile, and cache only after Continue so
    // a loaded name still gives the rider a chance to change it.
    var handleNeeded by remember(activePubkey) { mutableStateOf<Boolean?>(if (activePubkey == null) false else null) }
    var suggestedProfile by remember(activePubkey) { mutableStateOf<NostrEvent?>(null) }
    val suggestedFields = suggestedProfile?.let {
        dev.forgesworn.skative.data.EveryoneFeedSync.parseProfile(it, System.currentTimeMillis() / 1000)
    }
    // The persona's name, when the login was a Sign in with Signet that
    // carried one; it wins over the public profile. The step still shows,
    // pre-filled and editable, and nothing is published until Continue.
    val signetConnection by container.signers.signetConnection.collectAsState()
    val personaName = dev.forgesworn.skative.identity.personaNameFor(signetConnection, activePubkey)
    val suggestedHandle = suggestedSkateHandle(suggestedProfile, personaName = personaName, now = System.currentTimeMillis() / 1000)
    LaunchedEffect(activePubkey) {
        val pubkey = activePubkey
        if (pubkey == null) {
            handleNeeded = false
            return@LaunchedEffect
        }
        if (!container.identity.profile.value.displayName.isNullOrBlank()) {
            handleNeeded = false
            return@LaunchedEffect
        }
        handleNeeded = null
        // The screen shows after a short wait, but the lookup carries on: a
        // name that arrives later still fills the box, if nothing is typed.
        kotlinx.coroutines.coroutineScope {
            val lookup = launch {
                lookupProfileForHandle(
                    pubkey = pubkey,
                    cache = container.ownProfiles,
                    awaitReady = { container.relayPool.awaitReady(it) },
                    queryFirst = { timeout, accept ->
                        container.relayPool.queryFirst(
                            listOf(Filter(authors = listOf(pubkey), kinds = listOf(0), limit = 1)), timeout, accept,
                        )
                    },
                    now = System.currentTimeMillis() / 1000,
                )?.let { suggestedProfile = it }
            }
            kotlinx.coroutines.withTimeoutOrNull(HANDLE_SCREEN_WAIT_MS) { lookup.join() }
            handleNeeded = true
        }
    }

    val screen = appScreenFor(onboardingComplete, visibilityExplainerShown, activePubkey, handleNeeded)
    val showingMain = screen == AppScreen.LOGGED_OUT || screen == AppScreen.MAIN
    val activity = LocalContext.current.findActivity()
    Box {
        // One composition site throughout login: directory state, launchers and its queued action survive.
        MainScaffold(
            visible = showingMain,
            enabledSports = enabledSports,
            versionName = versionName,
            onToggleSport = { sport, checked ->
                val next = if (checked) enabledSports + sport else enabledSports - sport
                scope.launch { preferences.setEnabledSports(next) }
            },
        )
        when (screen) {
        AppScreen.ONBOARDING -> OnboardingScreen(
            // The only place that marks onboarding done. Settings changes the
            // sports list without touching it, so turning the last sport off
            // there lands on the Bag's empty state rather than dropping the
            // rider back into first-run.
            onFinished = { chosen ->
                scope.launch { preferences.completeOnboarding(chosen) }
            },
        )
        // Confirm the suggested name once; returning riders keep their
        // saved handle and skip this step.
        AppScreen.SKATE_HANDLE -> SkateHandleScreen(
            initialHandle = suggestedHandle,
            onSaved = { handle ->
                val owner = container.signers.requirePubkey()
                container.identity.setProfile(handle, suggestedFields?.nip05 ?: container.identity.profile.value.nip05, expectedOwner = owner)
                handleNeeded = false
                // Keeping the existing public name needs no new publish.
                if (handle != suggestedFields?.displayName?.trim()) {
                    scope.launch {
                        runCatching {
                            container.publisher.publishSkateHandle(handle, expectedOwner = owner)
                            container.outbox.kick()
                        }
                    }
                }
            },
        )
        // Shown exactly once, right after sports are chosen and before the
        // rider ever sees a per-clip visibility picker (decisions-v0.2 §4).
        AppScreen.VISIBILITY_EXPLAINER -> VisibilityExplainerScreen(
            onDone = { scope.launch { preferences.setVisibilityExplainerShown() } },
        )
        AppScreen.LOADING, AppScreen.LOGGED_OUT, AppScreen.MAIN -> Unit
        }
        LoginGateHost(readyToContinue = screen == AppScreen.MAIN)
        // Registered after the retained NavHost: setup Back must not pop the hidden directory.
        BackHandler(enabled = !showingMain) { activity?.finish() }
    }
}

/** How long a new login waits on its public profile before showing the handle step; the lookup then carries on. */
private const val HANDLE_SCREEN_WAIT_MS = 6_000L

/** Which top-level screen [SkativeApp] shows. Kept as data, not composables, so the choice is testable on its own. */
internal enum class AppScreen { LOADING, LOGGED_OUT, ONBOARDING, SKATE_HANDLE, VISIBILITY_EXPLAINER, MAIN }

/**
 * The landing choice (login-gate plan, part C): logged out always wins,
 * whatever onboarding has or has not happened, so the directory is what a
 * fresh install *and* a rider who has just logged out both land on. Only once
 * logged in does the rest of first run -- the sport pick, the skate-handle
 * question, the visibility explainer -- get a turn, in that order, and only
 * for the steps a returning rider has not already finished.
 */
internal fun appScreenFor(
    onboardingComplete: Boolean?,
    visibilityExplainerShown: Boolean?,
    activePubkey: String?,
    /** Null while the kind 0 lookup for a fresh login is still running. */
    handleNeeded: Boolean?,
): AppScreen = when {
    onboardingComplete == null || visibilityExplainerShown == null -> AppScreen.LOADING
    activePubkey == null -> AppScreen.LOGGED_OUT
    onboardingComplete == false -> AppScreen.ONBOARDING
    handleNeeded == null -> AppScreen.LOADING
    handleNeeded -> AppScreen.SKATE_HANDLE
    visibilityExplainerShown == false -> AppScreen.VISIBILITY_EXPLAINER
    else -> AppScreen.MAIN
}

@Composable
private fun MainScaffold(
    visible: Boolean,
    enabledSports: Set<Sport>,
    versionName: String,
    onToggleSport: (Sport, Boolean) -> Unit,
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = BottomNavItems.any { it.route == currentRoute }

    // A `bunker://` or `nostrconnect://` link the launcher handed to
    // MainActivity. Routed here rather than consumed here: the Identity view
    // model takes it out of the container and drops it into the paste field,
    // and the rider presses Connect themselves.
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context) }
    val activePubkey by container.signers.activePubkey.collectAsState()
    val pendingSignerUri by container.pendingSignerUri.collectAsState()
    LaunchedEffect(pendingSignerUri) {
        if (pendingSignerUri != null && currentRoute != SkativeDestinations.IDENTITY) {
            navController.navigate(SkativeDestinations.IDENTITY) { launchSingleTop = true }
        }
    }

    // §35 session 3 (review): a badge on Friends for anything waiting on the
    // rider there. Both flows are already what the Friends screen itself
    // shows (`FriendsUiState.offers`, `.games`); this is the same two, read
    // once more for the one badge outside that screen.
    val showFriendsBadge by remember {
        combine(container.offers.observeInbox(), container.games.observeGames()) { offers, games ->
            friendsBadge(offers, games, container.games.me())
        }
    }.collectAsState(initial = false)

    // §45: what is waiting only because My Signet is quiet, over the tabs.
    val pendingSends by container.outbox.pendingSendCount.collectAsState(initial = 0)

    val startDestination = remember { if (activePubkey == null) SkativeDestinations.SPOTS else SkativeDestinations.BAG }
    val addClipAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Pair<String, List<String>>>(container.loginGate, "directory:add-clip") { (id, spotSports) ->
        val sport = Sport.pickTaggingSport(spotSports, enabledSports)
        container.loginNavigation.request(SkativeDestinations.addClip(sport.id, id))
    }
    val pendingNavigation by container.loginNavigation.pending.collectAsState()
    var navigationOwner by remember { mutableStateOf(activePubkey) }
    LaunchedEffect(activePubkey, visible, pendingNavigation, currentRoute) {
        if (navigationOwner != activePubkey) {
            if (navigationOwner != null) {
                // Logout/account change discards the old rider's live and saved tab stacks.
                navController.graph.forEach { navController.clearBackStack(it.id) }
                navController.navigate(if (activePubkey == null) SkativeDestinations.SPOTS else SkativeDestinations.BAG) {
                    popUpTo(navController.graph.id) { inclusive = true }
                    launchSingleTop = true
                }
            }
            navigationOwner = activePubkey
        }
        if (activePubkey == null && currentRoute != null && !loggedOutRouteAllowed(currentRoute)) {
            navController.navigate(SkativeDestinations.SPOTS) {
                popUpTo(navController.graph.id) { inclusive = true }
                launchSingleTop = true
            }
        }
        val request = pendingNavigation
        if (request != null && visible) {
            if (request.owner == activePubkey) {
                if (request.tab) navController.navigate(request.route) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                } else navController.navigateOnce(request.route)
            }
            container.loginNavigation.consume(request)
        }
    }
    val gatedRoute = dev.forgesworn.skative.ui.identity.rememberGatedAction<Pair<String, Boolean>>(
        container.loginGate, "navigation",
    ) { (route, tab) -> container.loginNavigation.request(route, tab) }
    fun navigateAfterLogin(route: String, tab: Boolean = false) {
        gatedRoute(route to tab)
    }
    // Settings is the gear on every top-level screen now, not a tab (§5).
    val openSettings: () -> Unit = { navController.navigateOnce(SkativeDestinations.SETTINGS) }
    // §32c: a tutorial opens in YouTube, or in Skative's own player when the rider chose that.
    val tutorialSettings by container.tutorialPreferences.settings.collectAsState(initial = TutorialSettings())
    val openTutorial: (String) -> Unit = { url ->
        if (opensInApp(tutorialSettings)) {
            navController.navigateOnce(SkativeDestinations.tutorialPlayer(url))
        } else {
            openTutorialInYouTube(context, url)
        }
    }
    // §29a: an uploaded tutorial always plays in Skative's own player; §32c's setting is about YouTube.
    val openUploadedTutorial: (String?, String) -> Unit = { from, id ->
        navController.navigateOnce(SkativeDestinations.tutorialVideo(from, id))
    }
    val downloadUploadedTutorial: (String, String, String) -> Unit = { from, id, hash ->
        navController.navigateOnce(SkativeDestinations.tutorialVideo(from, id, downloadHash = hash))
    }
    RetainedContent(visible && navigationOwner == activePubkey && (activePubkey != null || currentRoute == null || loggedOutRouteAllowed(currentRoute))) {
    CompositionLocalProvider(LocalOpenTutorial provides openTutorial, LocalOpenUploadedTutorial provides openUploadedTutorial, LocalDownloadUploadedTutorial provides downloadUploadedTutorial) {
    Scaffold(
        bottomBar = {
            if (!showBottomBar) return@Scaffold
            Column {
                PendingSendsLine(
                    count = pendingSends,
                    onOpenMySignet = {
                        container.signetReconnect.nudge(force = true)
                        openMySignet(context)
                    },
                )
                NavigationBar {
                    BottomNavItems.forEach { item ->
                        NavigationBarItem(
                            selected = currentRoute == item.route,
                            onClick = {
                                val goThere = {
                                    navController.navigate(item.route) {
                                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                                // The rider's own tabs stay visible; a logged-out
                                // tap continues there after login.
                                if (item.route in GatedTabs) {
                                    navigateAfterLogin(item.route, tab = true)
                                } else {
                                    goThere()
                                }
                            },
                            icon = {
                                if (item.route == SkativeDestinations.FRIENDS && showFriendsBadge) {
                                    BadgedBox(badge = { Badge() }) {
                                        Icon(bottomNavIcon(item.route), contentDescription = item.label)
                                    }
                                } else {
                                    Icon(bottomNavIcon(item.route), contentDescription = item.label)
                                }
                            },
                            label = { Text(item.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = startDestination,
            // Every destination brings its own Scaffold (top bar, or just the
            // status-bar inset). Padding alone does not tell those inner
            // Scaffolds that the status bar and the navigation bar have already
            // been accounted for here, so without consuming the insets the
            // system bars get inset twice and a dead band appears above the
            // Bag's tab row.
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
        ) {
            appDestination(SkativeDestinations.BAG) { bagEntry ->
                // Where a Bag player was left, for the row to scroll back to (§5).
                val returned by bagEntry.savedStateHandle
                    .getStateFlow<String?>(PlayerReturn.BAG_KEY, null)
                    .collectAsState()
                // A restored destination must respect the gate too.
                if (activePubkey == null) {
                    LaunchedEffect(Unit) {
                        navController.navigate(SkativeDestinations.SPOTS) {
                            popUpTo(SkativeDestinations.BAG) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                } else {
                    HomeScreen(
                        enabledSports = Sport.entries.filter { it in enabledSports },
                        onAddClip = { sport -> navController.navigateOnce(SkativeDestinations.addClip(sport.id)) },
                        onTagTrain = { sport -> navController.navigateOnce(SkativeDestinations.addTrain(sport.id)) },
                        onTagLine = { sport -> navController.navigateOnce(SkativeDestinations.addLine(sport.id)) },
                        // The Bag's own tab, not a guess: §35 review found "Tag
                        // now" re-guessing the sport after the roll rather than
                        // remembering the tab it was opened from.
                        onRollCamera = { sport -> navController.navigateOnce(SkativeDestinations.roll(sport.id)) },
                        onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                        onOpenTrain = { trainId -> navController.navigateOnce(SkativeDestinations.train(trainId)) },
                        onOpenTrick = { sport, trickId -> navController.navigateOnce(SkativeDestinations.trick(sport.id, trickId)) },
                        onOpenTricks = { sport -> navController.navigateOnce(SkativeDestinations.tricks(sport.id)) },
                        onMakePart = { sport -> navController.navigateOnce(SkativeDestinations.part(sport.id)) },
                        onOpenParts = { sport -> navController.navigateOnce(SkativeDestinations.parts(sport.id)) },
                        // §39: the Bag's map's "not yet" pins open the Spots
                        // map's own screen, the same place a tap on the Spots
                        // map itself goes.
                        onOpenSpot = { spotId -> navController.navigateOnce(SkativeDestinations.spot(spotId)) },
                        // §36b: "Make it a game" on a friend's suggestion opens
                        // their page with the challenge dialog already up.
                        onChallengeFriend = { pubkey, sport ->
                            navController.navigateOnce(SkativeDestinations.friend(pubkey, sport.id))
                        },
                        onSearch = { navController.navigateOnce(SkativeDestinations.SEARCH) },
                        onOpenSettings = openSettings,
                        // §3: Latest's "See all" is the Timeline, as a tab.
                        onOpenTimeline = {
                            navController.navigate(SkativeDestinations.TIMELINE) {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        returnedTo = BagReturn.decode(returned),
                        onReturnHandled = { bagEntry.savedStateHandle[PlayerReturn.BAG_KEY] = null },
                    )
                }
            }
            appDestination(SkativeDestinations.FEED) { feedEntry ->
                // Where a Feed player was left, for its day row to scroll back to (§5).
                val returned by feedEntry.savedStateHandle
                    .getStateFlow<String?>(PlayerReturn.FEED_KEY, null)
                    .collectAsState()
                // A restored destination must respect the gate too, as the Bag does.
                if (activePubkey == null) {
                    LaunchedEffect(Unit) {
                        navController.navigate(SkativeDestinations.SPOTS) {
                            popUpTo(SkativeDestinations.FEED) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                } else {
                    FeedScreen(
                        onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                        onOpenSettings = openSettings,
                        returnedTo = PlayerReturn.decode(returned),
                        onReturnHandled = { feedEntry.savedStateHandle[PlayerReturn.FEED_KEY] = null },
                    )
                }
            }
            appDestination(SkativeDestinations.SEARCH) {
                SearchScreen(
                    enabledSports = Sport.entries.filter { it in enabledSports },
                    onBack = navController.popFromHere(),
                    onOpenTrick = { sport, trickId -> navController.navigateOnce(SkativeDestinations.trick(sport.id, trickId)) },
                    // "Your clips" is one row the player pages (navigation
                    // overhaul §3). A clip is the rider's own, so opening one is
                    // gated like the Bag it lives in (part C decisions).
                    onOpenDeck = { deck -> navigateAfterLogin(deck.route()) },
                )
            }
            appDestination(
                route = SkativeDestinations.TRICK,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.TRICK_ARG) { type = NavType.StringType },
                ),
            ) { entry ->
                val sportId = entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty()
                val trickId = entry.arguments?.getString(SkativeDestinations.TRICK_ARG).orEmpty()
                val sport = Sport.fromIdOrNull(sportId)
                if (sport == null) {
                    // A sport id this build does not know -- an old back
                    // stack, a bad deep link -- goes back rather than
                    // throwing out of Sport.fromId mid-composition.
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    TrickScreen(
                        sport = sport,
                        trickId = trickId,
                        onBack = navController.popFromHere(),
                        onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                        onOpenTrick = { relatedTrickId ->
                            navController.navigateOnce(SkativeDestinations.trick(sportId, relatedTrickId))
                        },
                        // §35 review: a "next variant" chip names this trick's
                        // own context; "Add a clip of this" names none and
                        // lets the tag step fall back to the trick's own
                        // default. Filming/importing is the rider's own, so
                        // it is gated here rather than at the Save inside the
                        // tagging flow (part C decisions).
                        onAddClip = { contextId ->
                            navigateAfterLogin(SkativeDestinations.addClip(sportId, trickId = trickId, contextId = contextId))
                        },
                        // §21f: a coach's listing is a spot record, so "Get
                        // coached" goes where every other listing does.
                        onOpenSpot = { spotId -> navController.navigateOnce(SkativeDestinations.spot(spotId)) },
                        onUploadTutorial = { navController.navigateOnce(SkativeDestinations.addTutorial(sportId, trickId)) },
                    )
                }
            }
            // Logged in only, like every route not on the logged-out list: an uploaded tutorial is the rider's own or a friend's.
            appDestination(
                route = SkativeDestinations.TUTORIAL_VIDEO,
                arguments = listOf(
                    navArgument(SkativeDestinations.TUTORIAL_ID_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.TUTORIAL_FROM_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument(SkativeDestinations.TUTORIAL_DOWNLOAD_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                dev.forgesworn.skative.ui.tutorial.TutorialVideoScreen(
                    from = entry.arguments?.getString(SkativeDestinations.TUTORIAL_FROM_ARG),
                    id = entry.arguments?.getString(SkativeDestinations.TUTORIAL_ID_ARG).orEmpty(),
                    downloadHash = entry.arguments?.getString(SkativeDestinations.TUTORIAL_DOWNLOAD_ARG),
                    onBack = navController.popFromHere(),
                )
            }
            appDestination(
                route = SkativeDestinations.ADD_TUTORIAL,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.TRICK_ARG) { type = NavType.StringType },
                ),
            ) { entry ->
                val sport = Sport.fromIdOrNull(entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty())
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    dev.forgesworn.skative.ui.tutorial.AddTutorialScreen(
                        sport = sport,
                        trickId = entry.arguments?.getString(SkativeDestinations.TRICK_ARG).orEmpty(),
                        onSaved = { navController.popBackStack() },
                        onCancel = navController.popFromHere(),
                    )
                }
            }
            // Logged in only, like every route not on the logged-out list: tutorials come from the rider's own saves and friends.
            appDestination(
                route = SkativeDestinations.TUTORIAL_PLAYER,
                arguments = listOf(navArgument(SkativeDestinations.TUTORIAL_URL_ARG) { type = NavType.StringType }),
            ) { entry ->
                dev.forgesworn.skative.ui.trick.TutorialPlayerScreen(
                    url = entry.arguments?.getString(SkativeDestinations.TUTORIAL_URL_ARG).orEmpty(),
                    onBack = navController.popFromHere(),
                )
            }
            appDestination(
                route = SkativeDestinations.TRICKS,
                arguments = listOf(navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val sport = Sport.fromIdOrNull(entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty())
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    TricksScreen(
                        sport = sport,
                        enabledSports = Sport.entries.filter { it in enabledSports },
                        onBack = navController.popFromHere(),
                        onOpenTrick = { each, trickId -> navController.navigateOnce(SkativeDestinations.trick(each.id, trickId)) },
                    )
                }
            }
            // Not in loggedOutRouteAllowed, so only a logged-in rider gets here (§37a.1).
            appDestination(
                route = SkativeDestinations.PART,
                arguments = listOf(navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val sport = Sport.fromIdOrNull(entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty())
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    dev.forgesworn.skative.ui.part.PartScreen(
                        sport = sport,
                        onBack = navController.popFromHere(),
                        onSavedPart = { id ->
                            navController.navigate(SkativeDestinations.savedPart(id)) {
                                popUpTo(entry.destination.id) { inclusive = true }
                                launchSingleTop = true
                            }
                        },
                        onOpenParts = { navController.navigateOnce(SkativeDestinations.parts(sport.id)) },
                    )
                }
            }
            appDestination(
                route = SkativeDestinations.PARTS,
                arguments = listOf(navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val sport = Sport.fromIdOrNull(entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty())
                if (sport == null) { LaunchedEffect(Unit) { navController.popBackStack() } }
                else dev.forgesworn.skative.ui.part.SavedPartsScreen(sport,
                    onBack = navController.popFromHere(),
                    onOpen = { navController.navigateOnce(SkativeDestinations.savedPart(it)) },
                    onNew = { navController.navigateOnce(SkativeDestinations.part(sport.id)) })
            }
            appDestination(
                route = SkativeDestinations.SAVED_PART,
                arguments = listOf(navArgument(SkativeDestinations.PART_ID_ARG) { type = NavType.StringType }),
            ) { entry ->
                dev.forgesworn.skative.ui.part.SavedPartScreen(
                    entry.arguments?.getString(SkativeDestinations.PART_ID_ARG).orEmpty(),
                    onBack = navController.popFromHere(),
                    onOpenClaim = { id -> navController.navigateOnce(dev.forgesworn.skative.ui.player.PlayerDeck.clip(id).route()) },
                )
            }
            appDestination(
                route = SkativeDestinations.ADD_CLIP,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.SPOT_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument(SkativeDestinations.SOURCE_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument(SkativeDestinations.TRICK_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument(SkativeDestinations.CONTEXT_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                val sportId = entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty()
                val sport = Sport.fromIdOrNull(sportId)
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    AddClipScreen(
                        sport = sport,
                        spotId = entry.arguments?.getString(SkativeDestinations.SPOT_ARG),
                        sourceVideoId = entry.arguments?.getString(SkativeDestinations.SOURCE_ARG),
                        trickId = entry.arguments?.getString(SkativeDestinations.TRICK_ARG),
                        contextId = entry.arguments?.getString(SkativeDestinations.CONTEXT_ARG),
                        onSaved = { navController.popBackStack() },
                        onCancel = navController.popFromHere(),
                        onOpenToSort = { navController.navigateOnce(SkativeDestinations.toSort(sport.id)) },
                    )
                }
            }
            appDestination(
                route = SkativeDestinations.TO_SORT,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.ROLL_ID_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                val sport = entry.arguments?.getString(SkativeDestinations.SPORT_ARG)?.let { Sport.fromIdOrNull(it) }
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    // §38b: each take goes through the ordinary tagging flow,
                    // and comes back here when it is saved.
                    ToSortScreen(
                        rollId = entry.arguments?.getString(SkativeDestinations.ROLL_ID_ARG),
                        onBack = navController.popFromHere(),
                        onTag = { sourceVideoId, trickId ->
                            navController.navigateOnce(
                                SkativeDestinations.addClip(sport.id, sourceVideoId = sourceVideoId, trickId = trickId),
                            )
                        },
                    )
                }
            }
            appDestination(
                route = SkativeDestinations.ROLL,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPORT_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                // The sport the rider had open when they launched the roll
                // camera (HomeScreen passes its current tab). Falling back to
                // the shared guess only covers a route reached with no sport
                // at all -- a deep link, or an old back stack entry from
                // before §35's fix.
                val routeSport = entry.arguments?.getString(SkativeDestinations.SPORT_ARG)
                    ?.let { Sport.fromIdOrNull(it) }
                RollScreen(
                    onBack = navController.popFromHere(),
                    // Straight from the snackbar into the tagging flow with
                    // the roll already picked (§16).
                    onTagNow = { sourceVideoId ->
                        val sport = routeSport ?: Sport.pickTaggingSport(emptyList(), enabledSports)
                        navController.navigateOnce(
                            SkativeDestinations.addClip(sport.id, sourceVideoId = sourceVideoId),
                        )
                    },
                    // §38b: Stop on a roll with quick keeps in it, or the
                    // To sort count on the screen (null: every roll's).
                    onToSort = { rollId ->
                        val sport = routeSport ?: Sport.pickTaggingSport(emptyList(), enabledSports)
                        navController.navigateOnce(SkativeDestinations.toSort(sport.id, rollId))
                    },
                )
            }
            appDestination(
                route = SkativeDestinations.ADD_TRAIN,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.SPOT_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                val sportId = entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty()
                val sport = Sport.fromIdOrNull(sportId)
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    AddTrainScreen(
                        sport = sport,
                        spotId = entry.arguments?.getString(SkativeDestinations.SPOT_ARG),
                        // Not navigateOnce: right after a popBackStack the new
                        // top entry has not been resumed yet, and the guard would
                        // swallow this. Fired once by a state change, not by a
                        // tap, so there is no double tap to guard against.
                        onSaved = { trainId ->
                            navController.popBackStack()
                            navController.navigate(SkativeDestinations.train(trainId)) { launchSingleTop = true }
                        },
                        onCancel = navController.popFromHere(),
                    )
                }
            }
            appDestination(
                route = SkativeDestinations.TRAIN,
                arguments = listOf(navArgument(SkativeDestinations.TRAIN_ARG) { type = NavType.StringType }),
            ) { entry ->
                TrainScreen(
                    trainId = entry.arguments?.getString(SkativeDestinations.TRAIN_ARG).orEmpty(),
                    onBack = navController.popFromHere(),
                    // A segment's claim is one clip out of a run, so it opens
                    // on a deck of one rather than on the run's other riders.
                    onOpenClaim = { claimId ->
                        navController.navigateOnce(PlayerDeck.clip(claimId, ClipOrigin.TRAIN).route())
                    },
                )
            }
            appDestination(
                route = SkativeDestinations.ADD_LINE,
                arguments = listOf(navArgument(SkativeDestinations.SPORT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val sport = Sport.fromIdOrNull(entry.arguments?.getString(SkativeDestinations.SPORT_ARG).orEmpty())
                if (sport == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    AddLineScreen(
                        sport = sport,
                        // Not navigateOnce, for the add-train route's reason:
                        // fired once by a state change, straight after a pop.
                        onSaved = { lineId ->
                            navController.popBackStack()
                            navController.navigate(SkativeDestinations.line(lineId)) { launchSingleTop = true }
                        },
                        onCancel = navController.popFromHere(),
                    )
                }
            }
            appDestination(
                route = SkativeDestinations.LINE,
                arguments = listOf(navArgument(SkativeDestinations.LINE_ARG) { type = NavType.StringType }),
            ) { entry ->
                LineScreen(
                    lineId = entry.arguments?.getString(SkativeDestinations.LINE_ARG).orEmpty(),
                    onBack = navController.popFromHere(),
                    // A trick's claim is an ordinary clip, so it opens on a deck of one.
                    onOpenClaim = { claimId -> navController.navigateOnce(PlayerDeck.clip(claimId, ClipOrigin.LINE).route()) },
                )
            }
            // Today's pattern and 0.4.3's (review P2-4): a back stack saved
            // before rows names the old destination, which must still exist.
            // One body for both, so they cannot drift apart.
            SkativeDestinations.PLAYER_ROUTES.forEach { playerRoute -> appDestination(
                route = playerRoute,
                arguments = listOfNotNull(
                    navArgument(SkativeDestinations.DECK_KIND_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.DECK_KEY_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.START_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument(SkativeDestinations.SHELF_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    }.takeIf { "{${SkativeDestinations.SHELF_ARG}}" in playerRoute },
                ),
            ) { entry ->
                val deck = PlayerDeck.fromRoute(
                    kind = entry.arguments?.getString(SkativeDestinations.DECK_KIND_ARG),
                    key = entry.arguments?.getString(SkativeDestinations.DECK_KEY_ARG),
                    start = entry.arguments?.getString(SkativeDestinations.START_ARG),
                    shelf = entry.arguments?.getString(SkativeDestinations.SHELF_ARG),
                )
                if (deck == null) {
                    // A route this build does not understand -- an old back
                    // stack, a bad deep link -- goes back rather than showing
                    // a black screen with nothing in it.
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    PlayerScreen(
                        onOpenTrick = { sport, trick -> navController.navigateOnce(SkativeDestinations.trick(sport, trick)) },
                        deck = deck,
                        onBack = navController.popFromHere(),
                        // A Bag or Feed player tells its screen where it was
                        // left, so that row comes back scrolled to that clip (§5).
                        onLeave = { shelfId, clipId ->
                            PlayerReturn.handBack(deck, shelfId, clipId)?.let { (handle, value) ->
                                navController.previousBackStackEntry?.savedStateHandle?.set(handle, value)
                            }
                        },
                        // Trains, friends and games are the rider's own, so a
                        // deck reached from an open screen (Trick, Spot) still
                        // gates these onward hops (part C decisions).
                        onOpenTrain = { trainId ->
                            navigateAfterLogin(SkativeDestinations.train(trainId))
                        },
                        onOpenLine = { lineId ->
                            navigateAfterLogin(SkativeDestinations.line(lineId))
                        },
                        onOpenSpot = { spotId -> navController.navigateOnce(SkativeDestinations.spot(spotId)) },
                        onOpenAuthor = { pubkey ->
                            navigateAfterLogin(SkativeDestinations.friend(pubkey))
                        },
                        // A player on top of this one, never in its place:
                        // Back comes back to the clip it was opened from.
                        onOpenDeck = { next -> navController.navigateOnceStacked(next.route()) },
                        onOpenGame = { gameId ->
                            navigateAfterLogin(SkativeDestinations.game(gameId))
                        },
                    )
                }
            } }
            appDestination(SkativeDestinations.TIMELINE) { timelineEntry ->
                // Where a Timeline player was left, for its session row to scroll back to (§5).
                val returned by timelineEntry.savedStateHandle
                    .getStateFlow<String?>(PlayerReturn.TIMELINE_KEY, null)
                    .collectAsState()
                TimelineScreen(
                    enabledSports = Sport.entries.filter { it in enabledSports },
                    onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                    onOpenLine = { lineId -> navController.navigateOnce(SkativeDestinations.line(lineId)) },
                    onOpenSettings = openSettings,
                    returnedTo = PlayerReturn.decode(returned),
                    onReturnHandled = { timelineEntry.savedStateHandle[PlayerReturn.TIMELINE_KEY] = null },
                )
            }
            appDestination(SkativeDestinations.SPOTS) {
                if (activePubkey == null) {
                    LoggedOutHome(
                        onOpenSpot = { spotId -> navController.navigateOnce(SkativeDestinations.spot(spotId)) },
                        onAddSpot = {
                            navigateAfterLogin(SkativeDestinations.SPOT_NEW)
                        },
                        onOpenEvent = { address -> navController.navigateOnce(SkativeDestinations.event(address)) },
                        onAddEvent = {
                            navigateAfterLogin(SkativeDestinations.newEvent())
                        },
                        // Settings stays reachable logged out: the gear on the landing.
                        onOpenSettings = openSettings,
                    )
                } else {
                    SpotsScreen(
                        onOpenSpot = { spotId -> navController.navigateOnce(SkativeDestinations.spot(spotId)) },
                        // Directory actions that write open the sheet and carry
                        // on after login (part C decisions).
                        onAddSpot = {
                            navigateAfterLogin(SkativeDestinations.SPOT_NEW)
                        },
                        onOpenEvent = { address -> navController.navigateOnce(SkativeDestinations.event(address)) },
                        onAddEvent = {
                            navigateAfterLogin(SkativeDestinations.newEvent())
                        },
                        onOpenSettings = openSettings,
                    )
                }
            }
            appDestination(
                route = SkativeDestinations.EVENT,
                arguments = listOf(navArgument(SkativeDestinations.EVENT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val eventAddress = entry.arguments?.getString(SkativeDestinations.EVENT_ARG).orEmpty()
                val justEdited by entry.savedStateHandle
                    .getStateFlow(SkativeDestinations.EVENT_EDITED_KEY, false)
                    .collectAsStateWithLifecycle()
                EventDetailScreen(
                    address = eventAddress,
                    onBack = navController.popFromHere(),
                    onOpenSpot = { id -> navController.navigateOnce(SkativeDestinations.spot(id)) },
                    onEdit = { navController.navigateOnce(SkativeDestinations.eventEdit(eventAddress)) },
                    justEdited = justEdited,
                    onEditedShown = { entry.savedStateHandle[SkativeDestinations.EVENT_EDITED_KEY] = false },
                )
            }
            appDestination(
                route = SkativeDestinations.EVENT_EDIT,
                arguments = listOf(navArgument(SkativeDestinations.EVENT_ARG) { type = NavType.StringType }),
            ) { entry ->
                AddEventScreen(
                    spotId = null,
                    editAddress = entry.arguments?.getString(SkativeDestinations.EVENT_ARG).orEmpty(),
                    onBack = navController.popFromHere(),
                    // Back to the detail, which says it saved: the detail is
                    // the screen this was opened from, and its view model is
                    // still there, so the word goes by way of the back stack.
                    onSaved = {
                        navController.previousBackStackEntry?.savedStateHandle
                            ?.set(SkativeDestinations.EVENT_EDITED_KEY, true)
                        navController.popBackStack()
                    },
                )
            }
            appDestination(
                route = SkativeDestinations.EVENT_NEW,
                arguments = listOf(
                    navArgument(SkativeDestinations.SPOT_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                AddEventScreen(
                    spotId = entry.arguments?.getString(SkativeDestinations.SPOT_ARG),
                    onBack = navController.popFromHere(),
                    onSaved = { address ->
                        navController.popBackStack()
                        navController.navigate(SkativeDestinations.event(address)) { launchSingleTop = true }
                    },
                )
            }
            appDestination(
                route = SkativeDestinations.SPOT,
                arguments = listOf(navArgument(SkativeDestinations.SPOT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val spotId = entry.arguments?.getString(SkativeDestinations.SPOT_ARG).orEmpty()
                SpotDetailScreen(
                    spotId = spotId,
                    onBack = navController.popFromHere(),
                    // Directory actions that write open the sheet and carry
                    // on after login (part C decisions).
                    onEdit = { id ->
                        navigateAfterLogin(SkativeDestinations.spotEdit(id))
                    },
                    // §35 review: a spot already says which sports it's for.
                    // Prefer whichever of those the rider also has enabled;
                    // only fall back to the shared guess when the spot names
                    // no sport this rider rides (an unclassified spot, or one
                    // whose sports this rider hasn't turned on).
                    onAddClipHere = { id, spotSports ->
                        addClipAfterLogin(id to spotSports)
                    },
                    onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                    onClaimSpot = { id ->
                        navigateAfterLogin(SkativeDestinations.spotClaim(id))
                    },
                    // A park links to whoever built it and a builder to the
                    // parks it built, so the detail screen can reach itself.
                    onOpenSpot = { id -> navController.navigateOnce(SkativeDestinations.spot(id)) },
                    onOpenEvent = { address -> navController.navigateOnce(SkativeDestinations.event(address)) },
                    onAddEvent = { id ->
                        navigateAfterLogin(SkativeDestinations.newEvent(id))
                    },
                    onSupport = { navController.navigateOnce(SkativeDestinations.SUPPORT) },
                )
            }
            appDestination(
                route = SkativeDestinations.SPOT_EDIT,
                arguments = listOf(navArgument(SkativeDestinations.SPOT_ARG) { type = NavType.StringType }),
            ) { entry ->
                SpotEditScreen(
                    spotId = entry.arguments?.getString(SkativeDestinations.SPOT_ARG),
                    onBack = navController.popFromHere(),
                    onSaved = { navController.popBackStack() },
                )
            }
            appDestination(
                route = SkativeDestinations.SPOT_CLAIM,
                arguments = listOf(navArgument(SkativeDestinations.SPOT_ARG) { type = NavType.StringType }),
            ) { entry ->
                val spotId = entry.arguments?.getString(SkativeDestinations.SPOT_ARG).orEmpty()
                ClaimSpotScreen(
                    spotId = spotId,
                    onBack = navController.popFromHere(),
                    onEditAsOwner = { id -> navController.navigateOnce(SkativeDestinations.spotEdit(id)) },
                )
            }
            appDestination(SkativeDestinations.SPOT_NEW) {
                SpotEditScreen(
                    spotId = null,
                    onBack = navController.popFromHere(),
                    onSaved = { spotId ->
                        navController.popBackStack()
                        navController.navigate(SkativeDestinations.spot(spotId)) { launchSingleTop = true }
                    },
                )
            }
            appDestination(SkativeDestinations.FRIENDS) {
                FriendsScreen(
                    onScan = { navController.navigateOnce(SkativeDestinations.SCAN_FRIEND) },
                    onOpenFriend = { pubkey -> navController.navigateOnce(SkativeDestinations.friend(pubkey)) },
                    onOpenGame = { gameId -> navController.navigateOnce(SkativeDestinations.game(gameId)) },
                    onOpenSettings = openSettings,
                    // §35 review: a challenge used to always guess the first
                    // enabled sport with no way to pick another; the dialog
                    // now offers every enabled sport when there's more than
                    // one.
                    enabledSports = Sport.entries.filter { it in enabledSports },
                )
            }
            appDestination(
                route = SkativeDestinations.GAME,
                arguments = listOf(navArgument(SkativeDestinations.GAME_ARG) { type = NavType.StringType }),
            ) { entry ->
                val gameId = entry.arguments?.getString(SkativeDestinations.GAME_ARG).orEmpty()
                GameScreen(
                    gameId = gameId,
                    onBack = navController.popFromHere(),
                    onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                    onRecordLive = { id -> navController.navigateOnce(SkativeDestinations.liveMove(id)) },
                )
            }
            appDestination(
                route = SkativeDestinations.LIVE_MOVE,
                arguments = listOf(navArgument(SkativeDestinations.GAME_ARG) { type = NavType.StringType }),
            ) { entry ->
                LiveMoveScreen(
                    gameId = entry.arguments?.getString(SkativeDestinations.GAME_ARG).orEmpty(),
                    // Sent or abandoned, the rider goes back to the game they
                    // came from -- §19 gives the live move no other exit.
                    onDone = { navController.popBackStack() },
                )
            }
            appDestination(SkativeDestinations.SCAN_FRIEND) {
                ScanFriendScreen(
                    onDone = { navController.popBackStack() },
                    // One scanner, two codes: a friend code adds someone, a
                    // claim code opens the in-person vouch for what they just
                    // landed (decisions v0.2 section 5).
                    onWitnessClaim = { payload ->
                        navController.navigate(SkativeDestinations.witnessClaim(payload)) {
                            popUpTo(SkativeDestinations.SCAN_FRIEND) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                )
            }
            appDestination(
                route = SkativeDestinations.WITNESS_CLAIM,
                arguments = listOf(navArgument(SkativeDestinations.PAYLOAD_ARG) { type = NavType.StringType }),
            ) { entry ->
                WitnessClaimScreen(
                    encodedPayload = entry.arguments?.getString(SkativeDestinations.PAYLOAD_ARG).orEmpty(),
                    onDone = { navController.popBackStack() },
                )
            }
            appDestination(
                route = SkativeDestinations.FRIEND,
                arguments = listOf(
                    navArgument(SkativeDestinations.PUBKEY_ARG) { type = NavType.StringType },
                    navArgument(SkativeDestinations.CHALLENGE_ARG) {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) { entry ->
                val pubkey = entry.arguments?.getString(SkativeDestinations.PUBKEY_ARG).orEmpty()
                FriendDetailScreen(
                    pubkey = pubkey,
                    enabledSports = Sport.entries.filter { it in enabledSports },
                    openChallengeIn = entry.arguments?.getString(SkativeDestinations.CHALLENGE_ARG)?.let { Sport.fromIdOrNull(it) },
                    onBack = navController.popFromHere(),
                    onOpenDeck = { deck -> navController.navigateOnce(deck.route()) },
                    onWitnessVouch = { key -> navController.navigateOnce(SkativeDestinations.witnessPicker(key)) },
                )
            }
            appDestination(
                route = SkativeDestinations.WITNESS_PICKER,
                arguments = listOf(navArgument(SkativeDestinations.PUBKEY_ARG) { type = NavType.StringType }),
            ) { entry ->
                WitnessPickerScreen(
                    pubkey = entry.arguments?.getString(SkativeDestinations.PUBKEY_ARG).orEmpty(),
                    onBack = navController.popFromHere(),
                )
            }
            appDestination(SkativeDestinations.SUPPORT) {
                SupportScreen(onBack = navController.popFromHere())
            }
            appDestination(SkativeDestinations.IDENTITY) {
                IdentityScreen(onBack = navController.popFromHere())
            }
            appDestination(SkativeDestinations.SETTINGS) {
                SettingsScreen(
                    // Not a tab any more (§5): it is reached from a gear, and goes back to it.
                    onBack = navController.popFromHere(),
                    versionName = versionName,
                    enabledSports = enabledSports,
                    onToggleSport = onToggleSport,
                    onOpenIdentity = { navController.navigateOnce(SkativeDestinations.IDENTITY) },
                    onOpenSupport = { navController.navigateOnce(SkativeDestinations.SUPPORT) },
                )
            }
        }
    }
    }
    }
}

/**
 * Back from the destination this is composed in, and only while it is still the top
 * of the stack. A double tap on a back arrow used to pop two entries: the second tap
 * landed while the first screen was still animating out, and popped the one under it.
 * Keyed on the entry rather than on its lifecycle, so a screen that leaves by itself
 * the moment it opens (a deleted clip, a missing game) still can.
 */
@Composable
private fun androidx.navigation.NavController.popFromHere(): () -> Unit {
    val here = androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner.current as? NavBackStackEntry
    return {
        if (here == null || currentBackStackEntry?.id == here.id) popBackStack()
    }
}

private fun bottomNavIcon(route: String) = when (route) {
    SkativeDestinations.BAG -> Icons.Filled.Backpack
    SkativeDestinations.FEED -> Icons.Filled.DynamicFeed
    SkativeDestinations.TIMELINE -> Icons.Filled.Timeline
    SkativeDestinations.SPOTS -> Icons.Filled.Place
    SkativeDestinations.FRIENDS -> Icons.Filled.People
    else -> Icons.Filled.Settings
}

internal fun loggedOutRouteAllowed(route: String): Boolean = route in setOf(
    SkativeDestinations.SPOTS, SkativeDestinations.SPOT, SkativeDestinations.EVENT,
    SkativeDestinations.SETTINGS, SkativeDestinations.IDENTITY, SkativeDestinations.SUPPORT,
)

private tailrec fun android.content.Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Retain public directory state during setup; account screens and their separate windows stop composing. */

private fun NavGraphBuilder.appDestination(
    route: String,
    arguments: List<NamedNavArgument> = emptyList(),
    content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable(route, arguments) { entry ->
        if (loggedOutRouteAllowed(route) || dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current) content(entry)
    }
}
