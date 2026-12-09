package dev.forgesworn.skative.ui.common

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.RectF
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.gson.JsonObject
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.ui.events.MapViewport
import dev.forgesworn.skative.ui.spots.CoarseLocation
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

/**
 * One pin: where it is, what it stands for, and whatever the style reads off
 * it.
 *
 * [id] is what comes back to `onPick`, so it is the caller's own key -- an
 * event address, a spot id -- and never an index into a list that will have
 * been rebuilt by the time the tap arrives. [properties] takes strings for
 * colours and labels and numbers for anything a cluster adds up; a style
 * expression can read either, and nothing else survives the crossing into
 * GeoJSON.
 */
data class MapPin(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val properties: Map<String, Any> = emptyMap(),
)

/** Where the camera opens: a box to fit, or a point at a zoom. */
sealed interface MapFrame {
    data class Bounds(
        val south: Double,
        val west: Double,
        val north: Double,
        val east: Double,
    ) : MapFrame

    data class Centre(val latitude: Double, val longitude: Double, val zoom: Double) : MapFrame

    companion object {
        /**
         * The country, for a map with nothing better to open on.
         *
         * The UK, roughly: Scilly to Shetland, Fermanagh to Lowestoft. It is
         * where §12's seed and §18's crawl both are, and it is the honest
         * answer when the app has not been told where the rider is -- which,
         * location being optional and coarse, is most of the time.
         */
        val UNITED_KINGDOM = Bounds(south = 49.8, west = -8.7, north = 60.9, east = 1.8)
    }
}

/**
 * How the pins draw.
 *
 * [colourProperty] wins over [colour] where a caller has one: the events map
 * colours a pin by its sport, the tricks map has a sport already (the Bag's
 * tab is the chip) and wants one colour for the lot. [labelProperty] is the
 * number written on the pin, which is §20c's clip count and nothing on the
 * events map.
 */
data class MapPinStyle(
    val radius: Float = 7f,
    val colour: Int = DEFAULT_PIN_COLOUR,
    val colourProperty: String? = null,
    val labelProperty: String? = null,
    /**
     * A numeric property the style engine adds up across a cluster.
     *
     * Without it a cluster counts *pins*, which on the tricks map would mean a
     * "3" standing for three parks sitting next to a "7" standing for seven
     * clips -- two numbers in the same shape meaning different things. With
     * it, a cluster reads in the same units as the pins it swallowed.
     */
    val clusterSumProperty: String? = null,
    /**
     * A numeric property naming each pin's own radius, in place of [radius]
     * (§39): the Bag's map draws a smaller pin for a spot the rider has not
     * filmed at yet, next to the ordinary-sized ones it has.
     */
    val radiusProperty: String? = null,
)

/**
 * The one map in Skative (decisions-v0.2 §18d, §20c).
 *
 * Two screens draw pins on tiles -- the events map and the map of the rider's
 * own tricks -- and they must draw them on the *same* map: the same MapLibre
 * renderer, the same clustering, and above all the same tile server, because
 * §18d's Settings row and its plain sentence about what opening a map tells
 * that server is written once and has to cover every map in the app. A second
 * map composable would be a second place for that sentence to stop being true.
 *
 * MapLibre Native with a vector style from a **third-party** tile server. That
 * is the whole reason the style URL is a Settings row rather than a constant:
 * opening a map tells whoever serves the tiles roughly where the rider is
 * looking, and nothing else in the app touches it. Tiles are fetched only
 * while this is composed -- the `MapView` is stopped and destroyed the moment
 * the rider leaves, so a map left on a background tab is not quietly
 * downloading a county.
 *
 * The library draws its own attribution and we leave it alone: OpenFreeMap and
 * OpenStreetMap are owed it, and a map that hid it would be a licence
 * violation dressed up as a design decision.
 *
 * Clustering is the style engine's (`cluster = true` on the source), not ours.
 * A hundred pins on one town is a smudge; the engine already knows how to
 * count them, and doing it ourselves would mean re-deciding at every zoom.
 *
 * ---
 *
 * The `MapView` itself, with its lifecycle forwarded and its disposal honest.
 *
 * `MapView` is an Android view with a native renderer behind it and its own
 * `onStart`/`onStop`; Compose does not know any of that, so every callback is
 * forwarded by hand -- `onLowMemory` included, which only ever arrives through
 * `ComponentCallbacks2` and would otherwise never reach the renderer holding
 * the biggest bitmaps on the screen. `onStop` and `onDestroy` in `onDispose`
 * are what make §18d's "tiles are fetched only while the map is open" true
 * rather than aspirational.
 *
 * **One `MapView` for the life of this screen**, and the style re-applied in
 * place when the rider changes the tile server. `AndroidView` calls its
 * factory once and keeps that view: a view remembered against the URL would
 * build a second one on a change that nothing ever attaches, while the
 * disposal of the first took the map off the screen for good.
 *
 * [reframeKey] is how a caller says "put the camera back where [frame] says".
 * The camera is otherwise the rider's: it is set when the style loads and then
 * left alone, so a map does not jump out from under a finger every time the
 * pins change. A screen whose frame is computed *from* the pins -- §20c fits
 * the ones it has -- passes something that changes when they do.
 */
@Composable
fun SkativeMap(
    styleUrl: String,
    pins: List<MapPin>,
    frame: MapFrame,
    onPick: (String) -> Unit,
    onStyleLoaded: () -> Unit,
    onStyleFailed: () -> Unit,
    modifier: Modifier = Modifier,
    pinStyle: MapPinStyle = MapPinStyle(),
    reframeKey: Any? = Unit,
    /**
     * What the rider can see, reported whenever the camera settles.
     *
     * A screen that decides *whether* to move the camera has to know where it
     * already is -- §18d's timeline only follows when nothing on the chosen
     * day is on screen -- and only the renderer knows that.
     */
    onViewport: (MapViewport) -> Unit = {},
    /**
     * Whether a reframe glides or jumps.
     *
     * The opening frame is a jump, because there is nothing to glide from.
     * A camera following the timeline eases, so a rider can see that the map
     * moved and roughly where from (§18d).
     */
    ease: Boolean = false,
    /**
     * The crosshair control, shown when true.
     *
     * A parameter on this map rather than something the Bag's own map screen
     * wires up on its own, because the tricks map and the events map both
     * need it -- the fix for "there is no where-am-I on the map" (bug sweep
     * 2026-09-15) is one button, not two -- and a future Spots-tab map
     * (§25n) reuses this same one rather than a third copy. It shares the
     * coarse-location permission every other "use my location" control in
     * the app already asks for ([CoarseLocation]): granted, a tap centres
     * the camera on the fix; not granted, a tap asks for it.
     */
    locateMe: Boolean = false,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember {
        ensureMapLibre(context)
        MapView(context).apply { onCreate(null) }
    }
    val map = remember { mutableStateOf<MapLibreMap?>(null) }
    val source = remember { mutableStateOf<GeoJsonSource?>(null) }
    // The listeners below are installed once and outlive any one composition,
    // so everything they read goes through a holder rather than being closed
    // over: a click handler born in the first frame must still call the
    // current callback and see the current pins.
    val current = rememberUpdatedState(pins)
    val pick = rememberUpdatedState(onPick)
    val loaded = rememberUpdatedState(onStyleLoaded)
    val failed = rememberUpdatedState(onStyleFailed)
    val camera = rememberUpdatedState(frame)
    val drawing = rememberUpdatedState(pinStyle)
    val viewport = rememberUpdatedState(onViewport)
    val gliding = rememberUpdatedState(ease)

    DisposableEffect(mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                // No ON_DESTROY branch: onDispose runs on the way out of the
                // composition either way, and destroying the renderer twice
                // is not something the native side forgives.
                else -> Unit
            }
        }

        val memory = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            // `ComponentCallbacks.onLowMemory` is deprecated in favour of
            // `onTrimMemory`, and is still the callback older devices send.
            // Both are forwarded, because the renderer is holding the biggest
            // bitmaps on the screen and either warning is the one that counts.
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onLowMemory() = mapView.onLowMemory()

            // The levels are deprecated too, and are still what the
            // platform sends. Anything short of "running low" is routine
            // housekeeping and not worth dropping tiles over.
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) mapView.onLowMemory()
            }
        }

        val failure = MapView.OnDidFailLoadingMapListener { failed.value() }

        lifecycle.addObserver(observer)
        context.registerComponentCallbacks(memory)
        mapView.addOnDidFailLoadingMapListener(failure)
        onDispose {
            mapView.removeOnDidFailLoadingMapListener(failure)
            runCatching { context.unregisterComponentCallbacks(memory) }
            lifecycle.removeObserver(observer)
            // Leaving a map means leaving the tile server alone.
            runCatching {
                mapView.onPause()
                mapView.onStop()
                mapView.onDestroy()
            }
        }
    }

    // The style, applied when the map arrives and again whenever the rider
    // points it at a different server. `setStyle` replaces everything, so the
    // source and the layers are added again inside the callback -- and the
    // old source is forgotten first, so the update below cannot write pins
    // into a source that no longer belongs to any style.
    LaunchedEffect(map.value, styleUrl) {
        val ready = map.value ?: return@LaunchedEffect
        source.value = null
        val drawn = drawing.value
        ready.setStyle(Style.Builder().fromUri(styleUrl)) { style ->
            val options = GeoJsonOptions()
                .withCluster(true)
                .withClusterMaxZoom(CLUSTER_MAX_ZOOM)
                .withClusterRadius(CLUSTER_RADIUS)
            drawn.clusterSumProperty?.let { property ->
                options.withClusterProperty(
                    CLUSTER_SUM,
                    Expression.sum(Expression.accumulated(), Expression.get(CLUSTER_SUM)),
                    Expression.get(property),
                )
            }
            val added = GeoJsonSource(SOURCE_PINS, collectionOf(current.value), options)
            style.addSource(added)
            style.addLayer(clusterCircles())
            style.addLayer(clusterCounts(drawn))
            style.addLayer(pinCircles(drawn))
            drawn.labelProperty?.let { style.addLayer(pinLabels(it)) }
            source.value = added
            ready.frameTo(camera.value, ease = false)
            loaded.value()
        }
    }

    // A caller that computes its frame from its pins asks for it again when
    // they change. The default key never changes, so for everyone else this
    // fires once, right after the style loaded, on the frame that was just
    // applied -- and never again under the rider's finger.
    LaunchedEffect(reframeKey, source.value) {
        if (source.value == null) return@LaunchedEffect
        map.value?.frameTo(camera.value, ease = gliding.value)
    }

    Box(modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = {
                mapView.also { view ->
                    // No onStart/onResume here: adding the lifecycle observer
                    // above replays the events needed to catch the view up with a
                    // lifecycle that is already resumed, and starting it twice
                    // would start the renderer twice.
                    view.getMapAsync { ready ->
                        map.value = ready
                        ready.addOnMapClickListener { latLng ->
                            onTap(ready, latLng, pick.value)
                        }
                        // On idle rather than on every frame: the question a
                        // caller asks of this is "what can the rider see now",
                        // and the answer mid-fling is a box nobody looked at.
                        ready.addOnCameraIdleListener {
                            val bounds = ready.projection.visibleRegion.latLngBounds
                            viewport.value(
                                MapViewport(
                                    south = bounds.latitudeSouth,
                                    west = bounds.longitudeWest,
                                    north = bounds.latitudeNorth,
                                    east = bounds.longitudeEast,
                                ),
                            )
                        }
                    }
                }
            },
            update = { source.value?.setGeoJson(collectionOf(pins)) },
        )
        if (locateMe) LocateMeButton(map = map.value, modifier = Modifier.align(Alignment.BottomStart).padding(16.dp))
    }
}

/**
 * "Where am I": the crosshair every map in the app shares.
 *
 * Granted, a tap reads a fresh fix and centres the camera on it -- close
 * enough to see the streets round the rider, the same zoom the events map
 * opens a single day's town on. Not granted, a tap asks, the same
 * [CoarseLocation.PERMISSION] dialog the Events and Spots tabs already show;
 * nothing moves until the rider answers, and a refusal leaves the button
 * exactly where it was for next time.
 */
@Composable
private fun LocateMeButton(map: MapLibreMap?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = rememberUpdatedState(map)
    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) scope.launch { centreOnFix(context, current.value) } }

    FloatingActionButton(
        onClick = {
            if (CoarseLocation.granted(context)) {
                scope.launch { centreOnFix(context, current.value) }
            } else {
                permission.launch(CoarseLocation.PERMISSION)
            }
        },
        modifier = modifier,
    ) {
        Icon(Icons.Filled.MyLocation, contentDescription = stringResource(R.string.use_my_location))
    }
}

/** A geohash fix, read once and thrown away the moment the camera has moved to it (§4, §12). */
private suspend fun centreOnFix(context: Context, map: MapLibreMap?) {
    val fix = CoarseLocation.geohash(context) ?: return
    val cell = Geohash.decode(fix) ?: return
    map?.frameTo(MapFrame.Centre(cell.latitude, cell.longitude, LOCATE_ME_ZOOM), ease = true)
}

/**
 * What a map says when the tiles will not come.
 *
 * A style URL can be well formed and still be nothing: a typo, a server that
 * has moved, a network that is not there. Without this a rider gets a grey
 * rectangle and no idea that the setting they changed is the reason -- and
 * shared, because there are two maps now and a warning that only one of them
 * drew would be a rider concluding the other map is simply broken.
 */
@Composable
fun MapTilesFailedRow(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context) }
    val scope = rememberCoroutineScope()
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Those map tiles would not load. The server in Settings → Network may be wrong, " +
                "or unreachable from here.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = {
                scope.launch {
                    container.networkSettings.setMapStyleUrl(NetworkSettings.DEFAULT_MAP_STYLE_URL)
                }
            },
        ) { Text("Restore the default map") }
    }
}

/** Where the camera sits: a box with room round it, or a point at a zoom. */
private fun MapLibreMap.frameTo(frame: MapFrame, ease: Boolean) {
    val update = when (frame) {
        is MapFrame.Bounds -> CameraUpdateFactory.newLatLngBounds(
            LatLngBounds.Builder()
                .include(LatLng(frame.south, frame.west))
                .include(LatLng(frame.north, frame.east))
                .build(),
            CAMERA_PADDING,
        )
        is MapFrame.Centre -> CameraUpdateFactory.newLatLngZoom(
            LatLng(frame.latitude, frame.longitude),
            frame.zoom,
        )
    }
    if (ease) easeCamera(update, EASE_MILLIS) else moveCamera(update)
}

/**
 * What a tap on the map means: a pin, a cluster, or nothing.
 *
 * A cluster is not a dead end -- tapping one zooms a step in towards it,
 * which is how the style engine splits it. A tap that only worked on a single
 * pin would leave a rider poking at a "12" that never opens.
 */
private fun onTap(map: MapLibreMap, at: LatLng, onPick: (String) -> Unit): Boolean {
    val point = map.projection.toScreenLocation(at)
    val box = RectF(point.x - TAP_SLOP, point.y - TAP_SLOP, point.x + TAP_SLOP, point.y + TAP_SLOP)

    val hit = map.queryRenderedFeatures(box, LAYER_PINS)
        .firstNotNullOfOrNull { it.getStringProperty(PROPERTY_ID) }
    if (hit != null) {
        onPick(hit)
        return true
    }

    val cluster = map.queryRenderedFeatures(box, LAYER_CLUSTERS).firstOrNull() ?: return false
    val centre = (cluster.geometry() as? Point)?.let { LatLng(it.latitude(), it.longitude()) } ?: at
    map.easeCamera(CameraUpdateFactory.newLatLngZoom(centre, map.cameraPosition.zoom + 1.0))
    return true
}

/**
 * MapLibre wants initialising once per process, before the first `MapView`.
 *
 * Here rather than in `SkativeApplication` deliberately: this loads a native
 * renderer, and a rider who never opens a map should never pay for it.
 * `hasInstance` makes the check cheap and the call idempotent.
 */
private fun ensureMapLibre(context: Context) {
    if (!MapLibre.hasInstance()) MapLibre.getInstance(context.applicationContext)
}

/** The pins as GeoJSON, one point each. */
private fun collectionOf(pins: List<MapPin>): FeatureCollection = FeatureCollection.fromFeatures(
    pins.map { pin ->
        // The properties object is built here rather than added to
        // afterwards: `fromGeometry(geometry)` leaves it null, and a feature
        // with no properties is one every `get` expression reads as absent.
        val properties = JsonObject().apply {
            addProperty(PROPERTY_ID, pin.id)
            pin.properties.forEach { (key, value) ->
                when (value) {
                    is Number -> addProperty(key, value)
                    is Boolean -> addProperty(key, value)
                    else -> addProperty(key, value.toString())
                }
            }
        }
        Feature.fromGeometry(Point.fromLngLat(pin.longitude, pin.latitude), properties)
    },
)

/** The blob a cluster draws, growing in steps rather than continuously. */
private fun clusterCircles(): CircleLayer = CircleLayer(LAYER_CLUSTERS, SOURCE_PINS).apply {
    setFilter(Expression.has(CLUSTER_COUNT))
    setProperties(
        PropertyFactory.circleColor(CLUSTER_COLOUR),
        PropertyFactory.circleStrokeWidth(1.5f),
        PropertyFactory.circleStrokeColor(CLUSTER_STROKE),
        PropertyFactory.circleRadius(
            Expression.step(
                Expression.toNumber(Expression.get(CLUSTER_COUNT)),
                Expression.literal(14),
                Expression.stop(10, Expression.literal(18)),
                Expression.stop(50, Expression.literal(24)),
            ),
        ),
    )
}

/** How much a cluster stands for, written on it: pins, or whatever they carry. */
private fun clusterCounts(style: MapPinStyle): SymbolLayer = SymbolLayer(LAYER_CLUSTER_COUNT, SOURCE_PINS).apply {
    setFilter(Expression.has(CLUSTER_COUNT))
    setProperties(
        PropertyFactory.textField(
            Expression.toString(Expression.get(if (style.clusterSumProperty != null) CLUSTER_SUM else CLUSTER_COUNT)),
        ),
        // Named explicitly, because the default font is not one an
        // OpenStreetMap style ships glyphs for and a missing font is a label
        // that silently never draws.
        PropertyFactory.textFont(arrayOf(LABEL_FONT)),
        PropertyFactory.textSize(12f),
        PropertyFactory.textColor(CLUSTER_TEXT),
        PropertyFactory.textAllowOverlap(true),
        PropertyFactory.textIgnorePlacement(true),
    )
}

/** One pin, in the caller's colour or in the one its own property names. */
private fun pinCircles(style: MapPinStyle): CircleLayer = CircleLayer(LAYER_PINS, SOURCE_PINS).apply {
    setFilter(Expression.not(Expression.has(CLUSTER_COUNT)))
    setProperties(
        PropertyFactory.circleStrokeWidth(1.5f),
        PropertyFactory.circleStrokeColor(CLUSTER_STROKE),
    )
    // The radius goes on separately for [colour]'s reason: a constant and a
    // per-pin expression are different `PropertyValue` types.
    val radiusProperty = style.radiusProperty
    if (radiusProperty != null) {
        setProperties(PropertyFactory.circleRadius(Expression.toNumber(Expression.get(radiusProperty))))
    } else {
        setProperties(PropertyFactory.circleRadius(style.radius))
    }
    // The colour goes on separately because the two ways of saying it are
    // two different `PropertyValue` types, and one call taking both would
    // erase to whatever they have in common.
    val colour = style.colourProperty
    if (colour != null) {
        setProperties(PropertyFactory.circleColor(Expression.toColor(Expression.get(colour))))
    } else {
        setProperties(PropertyFactory.circleColor(style.colour))
    }
}

/**
 * The number on a pin, for the maps that count something (§20c).
 *
 * Drawn only where that count is more than zero (§39): the Bag's map now
 * carries a "not yet" pin for every unfilmed spot too, each stamped with a
 * zero so a cluster's sum stays arithmetic rather than a mix of pins with
 * and without the property -- and a "0" written on every spot the rider has
 * never been to would be noise, not information.
 */
private fun pinLabels(property: String): SymbolLayer = SymbolLayer(LAYER_PIN_LABEL, SOURCE_PINS).apply {
    setFilter(
        Expression.all(
            Expression.not(Expression.has(CLUSTER_COUNT)),
            Expression.gt(Expression.toNumber(Expression.get(property)), Expression.literal(0)),
        ),
    )
    setProperties(
        PropertyFactory.textField(Expression.toString(Expression.get(property))),
        PropertyFactory.textFont(arrayOf(LABEL_FONT)),
        PropertyFactory.textSize(12f),
        PropertyFactory.textColor(CLUSTER_TEXT),
        PropertyFactory.textAllowOverlap(true),
        PropertyFactory.textIgnorePlacement(true),
    )
}

private const val SOURCE_PINS = "skative-pins"
private const val LAYER_PINS = "skative-pins-circles"
private const val LAYER_PIN_LABEL = "skative-pins-labels"
private const val LAYER_CLUSTERS = "skative-pins-clusters"
private const val LAYER_CLUSTER_COUNT = "skative-pins-cluster-count"
private const val CLUSTER_COUNT = "point_count"
private const val CLUSTER_SUM = "skative_cluster_sum"
private const val PROPERTY_ID = "skative_id"
private const val LABEL_FONT = "Noto Sans Regular"

/**
 * ARGB, written out rather than pulled from the theme: a style is not
 * composable. Stroke and text are Bone (guidelines §40); the cluster fill is
 * its own colour, apart from the brand palette so the clusters read as map
 * chrome rather than a brand accent.
 */
private const val CLUSTER_COLOUR = 0xFF3C4250.toInt()
private const val CLUSTER_STROKE = 0xFFF8F8F6.toInt()
private const val CLUSTER_TEXT = 0xFFF8F8F6.toInt()
internal const val DEFAULT_PIN_COLOUR = 0xFF3C4250.toInt()

private const val CLUSTER_MAX_ZOOM = 13
private const val CLUSTER_RADIUS = 50
private const val CAMERA_PADDING = 48

/** Close enough to see the rider's own street, not just their town. */
private const val LOCATE_ME_ZOOM = 15.0

/** How long a following camera takes to get there: long enough to be seen, short enough not to wait (§18d). */
private const val EASE_MILLIS = 450
private const val TAP_SLOP = 24f
