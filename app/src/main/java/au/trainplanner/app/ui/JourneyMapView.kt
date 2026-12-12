package au.trainplanner.app.ui

import android.annotation.SuppressLint
import android.util.Log
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import au.trainplanner.routing.JourneyMap
import kotlinx.coroutines.delay
import au.trainplanner.routing.MapLegKind
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression.all
import org.maplibre.android.style.expressions.Expression.eq
import org.maplibre.android.style.expressions.Expression.geometryType
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.expressions.Expression.literal
import org.maplibre.android.style.expressions.Expression.match
import org.maplibre.android.style.expressions.Expression.neq
import org.maplibre.android.style.expressions.Expression.stop
import org.maplibre.android.style.expressions.Expression.toColor
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.layers.PropertyFactory.lineCap
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.lineDasharray
import org.maplibre.android.style.layers.PropertyFactory.lineJoin
import org.maplibre.android.style.layers.PropertyFactory.lineWidth
import org.maplibre.android.style.layers.PropertyFactory.symbolSortKey
import org.maplibre.android.style.layers.PropertyFactory.textAllowOverlap
import org.maplibre.android.style.layers.PropertyFactory.textAnchor
import org.maplibre.android.style.layers.PropertyFactory.textField
import org.maplibre.android.style.layers.PropertyFactory.textFont
import org.maplibre.android.style.layers.PropertyFactory.textHaloColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloWidth
import org.maplibre.android.style.layers.PropertyFactory.textOffset
import org.maplibre.android.style.layers.PropertyFactory.textOptional
import org.maplibre.android.style.layers.PropertyFactory.textRadialOffset
import org.maplibre.android.style.layers.PropertyFactory.textVariableAnchor
import org.maplibre.android.style.layers.PropertyFactory.textSize
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import au.trainplanner.routing.Vehicle

/**
 * Map tiles: OpenFreeMap (openfreemap.org), free OpenStreetMap vector tiles with no API key,
 * no sign-up and no usage limit. "Positron" is a pale grey style, so the coloured journey
 * stands out; it still shows streets, suburbs and the railway lines.
 */
private const val STYLE_URL = "https://tiles.openfreemap.org/styles/positron"

/** Used when the tiles can't be reached (no internet): the journey on a plain background. */
private const val OFFLINE_STYLE = """{"version":8,"name":"Offline","sources":{},
"glyphs":"https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf",
"layers":[{"id":"background","type":"background","paint":{"background-color":"#EEF0F2"}}]}"""

private const val SOURCE = "journey"
private const val TAG = "JourneyMap"

/**
 * The Map tab: the selected option's journey over the whole network, filling the screen,
 * with arrows to step through the options and the legend in the top left corner.
 */
@Composable
fun JourneyMapPane(
    title: String,
    subtitle: String,
    map: JourneyMap?,
    trains: List<Pair<Vehicle, Boolean>>,
    trainsNote: String,
    canPrev: Boolean,
    canNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onPrev, enabled = canPrev) { Text("‹", style = MaterialTheme.typography.titleLarge) }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(subtitle, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onNext, enabled = canNext) { Text("›", style = MaterialTheme.typography.titleLarge) }
        }
        if (trainsNote.isNotEmpty() && map != null && !map.isEmpty) {
            Text(trainsNote, style = MaterialTheme.typography.bodySmall, color = Color(TRAIN_BLUE))
        }
        if (map == null || map.isEmpty) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(if (map == null) "Loading the map…" else "No positions for these stations in the timetable.")
            }
        } else {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                JourneyMapView(map, trains, Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)))
                Surface(
                    Modifier.align(Alignment.TopStart).padding(8.dp),
                    shape = RoundedCornerShape(8.dp),
                    tonalElevation = 3.dp,
                ) { Box(Modifier.padding(8.dp)) { MapLegend(map) } }
            }
        }
    }
}

@Composable
private fun MapLegend(map: JourneyMap) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (leg in map.legs) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(width = 18.dp, height = 6.dp).background(Color(leg.color), RoundedCornerShape(3.dp)))
                val what = when (leg.kind) {
                    MapLegKind.WALK -> "Walk (dashed)"
                    MapLegKind.BUS -> "Replacement bus: ${leg.line?.removeSuffix(" replacement bus") ?: "bus"} (orange, dashed)"
                    MapLegKind.TRAIN -> "${leg.line} train"
                }
                Text("  $what", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun JourneyMapView(journey: JourneyMap, trains: List<Pair<Vehicle, Boolean>>, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context).apply {
            onCreate(null)
            // Keep pans and pinches on the map instead of scrolling the page.
            setOnTouchListener { v, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
        }
    }
    var mapLibre by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }

    DisposableEffect(lifecycle, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        // Catch up if the screen is already running.
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) mapView.onStart()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) mapView.onResume()
        var failedOnce = false
        val onFail = MapView.OnDidFailLoadingMapListener { message ->
            Log.w(TAG, "Map tiles failed to load ($message); drawing without them")
            if (!failedOnce) {
                failedOnce = true
                mapLibre?.setStyle(Style.Builder().fromJson(OFFLINE_STYLE)) { style = it }
            }
        }
        mapView.addOnDidFailLoadingMapListener(onFail)
        mapView.getMapAsync { m ->
            // Pinch and double-tap zoom, drag to move; no turning or tilting.
            m.uiSettings.isZoomGesturesEnabled = true
            m.uiSettings.isDoubleTapGesturesEnabled = true
            m.uiSettings.isRotateGesturesEnabled = false
            m.uiSettings.isTiltGesturesEnabled = false
            mapLibre = m
            m.setStyle(Style.Builder().fromUri(STYLE_URL)) { style = it }
        }
        onDispose {
            lifecycle.removeObserver(observer)
            mapView.removeOnDidFailLoadingMapListener(onFail)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    // Draw (or redraw) the journey whenever it or the style changes.
    LaunchedEffect(journey, style) {
        val s = style ?: return@LaunchedEffect
        val m = mapLibre ?: return@LaunchedEffect
        draw(s, journey)
        // Fitting the camera needs the view's size, which it may not have had yet.
        while (mapView.width == 0 || mapView.height == 0) delay(16)
        val bounds = LatLngBounds.from(journey.north, journey.east, journey.south, journey.west)
        // Room at the sides for the station names next to the end markers.
        val side = (mapView.width / 4).coerceAtLeast(48)
        val topBottom = (mapView.height / 10).coerceAtLeast(32)
        m.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, side, topBottom, side, topBottom))
    }

    // Live trains on top, redrawn as new positions come in, without moving the camera.
    LaunchedEffect(trains, style) {
        val s = style ?: return@LaunchedEffect
        drawTrains(s, trains)
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}

private const val TRAINS = "live-trains"
private const val TRAIN_BLUE = 0xFF1565C0

/** Your train as a blue dot, other trains on the same lines as small grey ones. */
private fun drawTrains(style: Style, trains: List<Pair<Vehicle, Boolean>>) {
    // Other trains first, so yours is drawn on top.
    val data = FeatureCollection.fromFeatures(
        trains.sortedBy { it.second }.map { (v, own) ->
            Feature.fromGeometry(Point.fromLngLat(v.lon, v.lat)).also { it.addStringProperty("kind", if (own) "own" else "other") }
        },
    )
    val existing = style.getSourceAs<GeoJsonSource>(TRAINS)
    if (existing != null) {
        existing.setGeoJson(data)
        return
    }
    style.addSource(GeoJsonSource(TRAINS, data))
    style.addLayer(
        CircleLayer(TRAINS, TRAINS).withProperties(
            circleRadius(match(get("kind"), literal(4.5f), stop("own", 7f))),
            circleColor(match(get("kind"), literal("#5F6368"), stop("own", colorHex(TRAIN_BLUE.toInt())))),
            circleStrokeColor("#FFFFFF"),
            circleStrokeWidth(match(get("kind"), literal(1f), stop("own", 2.5f))),
        ),
    )
}

private fun colorHex(argb: Int) = "#%06X".format(argb and 0xFFFFFF)

private fun features(journey: JourneyMap): FeatureCollection {
    val features = ArrayList<Feature>()
    for (leg in journey.legs) {
        val f = Feature.fromGeometry(LineString.fromLngLats(leg.points.map { Point.fromLngLat(it.lon, it.lat) }))
        f.addStringProperty("kind", leg.kind.name.lowercase())
        f.addStringProperty("color", colorHex(leg.color))
        features.add(f)
    }
    for (stop in journey.stops) {
        val f = Feature.fromGeometry(Point.fromLngLat(stop.at.lon, stop.at.lat))
        f.addStringProperty("name", stop.name)
        f.addStringProperty("role", stop.role.name.lowercase())
        features.add(f)
    }
    return FeatureCollection.fromFeatures(features)
}

/** Adds the journey's source and layers to the style once, then only replaces the data. */
private fun draw(style: Style, journey: JourneyMap) {
    val data = features(journey)
    val existing = style.getSourceAs<GeoJsonSource>(SOURCE)
    if (existing != null) {
        existing.setGeoJson(data)
        return
    }
    style.addSource(GeoJsonSource(SOURCE, data))
    val isLine = eq(geometryType(), literal("LineString"))
    val solid = all(isLine, eq(get("kind"), "train"))
    // A white casing under every line keeps it readable over streets and other railways.
    style.addLayer(
        LineLayer("journey-casing", SOURCE).withFilter(isLine).withProperties(
            lineColor("#FFFFFF"), lineWidth(9f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ),
    )
    style.addLayer(
        LineLayer("journey-trains", SOURCE).withFilter(solid).withProperties(
            lineColor(toColor(get("color"))), lineWidth(6f), lineCap(Property.LINE_CAP_ROUND), lineJoin(Property.LINE_JOIN_ROUND),
        ),
    )
    style.addLayer(
        LineLayer("journey-dashed", SOURCE)
            .withFilter(all(isLine, neq(get("kind"), "train")))
            .withProperties(lineColor(toColor(get("color"))), lineWidth(5f), lineDasharray(arrayOf(1.2f, 1.2f))),
    )
    val isPoint = eq(geometryType(), literal("Point"))
    style.addLayer(
        CircleLayer("journey-stops", SOURCE).withFilter(isPoint).withProperties(
            circleRadius(match(get("role"), literal(3.5f), stop("start", 8f), stop("end", 8f), stop("change", 7f))),
            circleColor(match(get("role"), literal("#FFFFFF"), stop("start", "#1B5E20"), stop("end", "#B71C1C"))),
            circleStrokeColor("#202124"),
            circleStrokeWidth(match(get("role"), literal(1f), stop("change", 2.5f))),
        ),
    )
    // Names of the start and end always, changes where there is room (each tries all four
    // sides of its marker), and the stops in between once zoomed in.
    style.addLayer(
        SymbolLayer("journey-labels", SOURCE).withFilter(all(isPoint, neq(get("role"), "stop")))
            .withProperties(
                textField(get("name")), textFont(arrayOf("Noto Sans Bold")), textSize(13f),
                textVariableAnchor(arrayOf(Property.TEXT_ANCHOR_LEFT, Property.TEXT_ANCHOR_RIGHT, Property.TEXT_ANCHOR_TOP, Property.TEXT_ANCHOR_BOTTOM)),
                textRadialOffset(0.9f),
                textHaloColor("#FFFFFF"), textHaloWidth(2f),
                textAllowOverlap(neq(get("role"), "change")),
                symbolSortKey(match(get("role"), literal(1f), stop("start", 0f), stop("end", 0f))),
            ),
    )
    style.addLayer(
        SymbolLayer("journey-stop-labels", SOURCE).withFilter(all(isPoint, eq(get("role"), "stop")))
            .withProperties(
                textField(get("name")), textFont(arrayOf("Noto Sans Regular")), textSize(11f),
                textAnchor(Property.TEXT_ANCHOR_LEFT), textOffset(arrayOf(0.8f, 0f)),
                textHaloColor("#FFFFFF"), textHaloWidth(1.5f), textOptional(true),
            ).also { it.minZoom = 12.5f },
    )
}
