package io.homeassistant.companion.android.tiles

import android.location.Location
import android.location.LocationManager
import androidx.core.content.getSystemService
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import io.homeassistant.companion.android.R
import io.homeassistant.companion.android.common.R as commonR
import io.homeassistant.companion.android.common.data.integration.Entity
import io.homeassistant.companion.android.common.data.integration.friendlyName
import io.homeassistant.companion.android.common.data.prefs.WearPrefsRepository
import io.homeassistant.companion.android.common.data.servers.ServerManager
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.guava.future
import timber.log.Timber

private const val TAG = "CompassTile"

/** Refresh interval in seconds — location data changes infrequently. */
internal const val COMPASS_TILE_DEFAULT_REFRESH_INTERVAL = 300L

/**
 * Distance threshold in meters below which a device_tracker or person entity is considered
 * co-located with the watch and is therefore excluded (i.e. treated as the user's own device).
 */
internal const val COMPASS_TILE_SAME_LOCATION_THRESHOLD_METERS = 50f

internal const val COMPASS_TILE_MAX_LOCATION_NAME_LENGTH = 12
private const val MAX_NEARBY_LOCATIONS = 3

/**
 * Represents a nearby Home Assistant location with pre-computed bearing and distance
 * relative to the user's current position.
 */
internal data class NearbyLocation(
    val name: String,
    val distanceMeters: Float,
    val bearing: Float,
)

/**
 * Maps a compass bearing in degrees (0–360) to an 8-direction Unicode arrow character.
 * 0° is North; angles increase clockwise.
 */
internal fun bearingToArrow(bearing: Float): String {
    val normalized = (bearing + 360f) % 360f
    return when {
        normalized < 22.5f || normalized >= 337.5f -> "↑"  // N
        normalized < 67.5f -> "↗"                          // NE
        normalized < 112.5f -> "→"                         // E
        normalized < 157.5f -> "↘"                         // SE
        normalized < 202.5f -> "↓"                         // S
        normalized < 247.5f -> "↙"                         // SW
        normalized < 292.5f -> "←"                         // W
        else -> "↖"                                         // NW
    }
}

/**
 * Formats a distance in meters into a compact human-readable string.
 * Values below 1 km are shown in metres; values at or above 1 km are shown in kilometres
 * with one decimal place.
 */
internal fun formatDistance(distanceMeters: Float): String {
    return if (distanceMeters < 1000f) {
        "${distanceMeters.toInt()} m"
    } else {
        "${"%.1f".format(distanceMeters / 1000f)} km"
    }
}

/**
 * Converts this entity into a [NearbyLocation] given pre-computed [distanceMeters] and [bearing],
 * or returns null if the entity is not a navigable location.
 *
 * Included entity types:
 * - `zone` entities that are not marked as passive and have latitude/longitude attributes.
 * - `device_tracker` and `person` entities with latitude/longitude attributes that are farther
 *   than [COMPASS_TILE_SAME_LOCATION_THRESHOLD_METERS] from the user (to exclude own devices).
 */
internal fun Entity.toNearbyLocation(
    distanceMeters: Float,
    bearing: Float,
    maxNameLength: Int = COMPASS_TILE_MAX_LOCATION_NAME_LENGTH,
): NearbyLocation? {
    if (!attributes.containsKey("latitude") || !attributes.containsKey("longitude")) return null

    return when (domain) {
        "zone" -> {
            val isPassive = attributes["passive"] as? Boolean ?: false
            if (isPassive) return null
            NearbyLocation(
                name = friendlyName.take(maxNameLength),
                distanceMeters = distanceMeters,
                bearing = bearing,
            )
        }
        "device_tracker", "person" -> {
            if (distanceMeters <= COMPASS_TILE_SAME_LOCATION_THRESHOLD_METERS) return null
            NearbyLocation(
                name = friendlyName.take(maxNameLength),
                distanceMeters = distanceMeters,
                bearing = bearing,
            )
        }
        else -> null
    }
}

/**
 * A Wear OS tile that shows the direction and distance to the three nearest Home Assistant
 * locations (non-passive zones, and device_tracker or person entities with GPS coordinates
 * that are not the user's own device). The tile is fully automatic — no configuration is
 * required. It uses the watch's last known GPS location to compute bearings and distances.
 */
@AndroidEntryPoint
class CompassTile : TileService() {

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    @Inject
    lateinit var serverManager: ServerManager

    @Inject
    lateinit var wearPrefsRepository: WearPrefsRepository

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<Tile> =
        serviceScope.future {
            if (requestParams.currentState.lastClickableId.isNotEmpty() &&
                wearPrefsRepository.getWearHapticFeedback()
            ) {
                hapticClick(applicationContext)
            }

            val tile = Tile.Builder()
                .setResourcesVersion("$TAG.${System.currentTimeMillis()}")
                .setFreshnessIntervalMillis(TimeUnit.SECONDS.toMillis(COMPASS_TILE_DEFAULT_REFRESH_INTERVAL))

            if (!serverManager.isRegistered()) {
                tile.setTileTimeline(
                    loggedOutTimeline(
                        context = this@CompassTile,
                        requestParams = requestParams,
                        title = commonR.string.compass_tile_label,
                        text = commonR.string.compass_tile_log_in,
                    ),
                ).build()
            } else {
                try {
                    val currentLocation = getCurrentWatchLocation()
                    val nearbyLocations = if (currentLocation != null) {
                        getNearbyLocations(currentLocation)
                    } else {
                        emptyList()
                    }
                    tile.setTileTimeline(
                        compassTimeline(currentLocation, nearbyLocations),
                    ).build()
                } catch (e: Exception) {
                    Timber.e(e, "Failed to load nearby locations for compass tile")
                    tile.setTileTimeline(
                        primaryLayoutTimeline(
                            context = this@CompassTile,
                            requestParams = requestParams,
                            title = null,
                            text = commonR.string.tile_fetch_entity_error,
                            actionText = commonR.string.refresh,
                            action = ActionBuilders.LoadAction.Builder().build(),
                        ),
                    ).build()
                }
            }
        }

    override fun onTileResourcesRequest(requestParams: ResourcesRequest): ListenableFuture<Resources> =
        serviceScope.future {
            Resources.Builder()
                .setVersion(requestParams.version)
                .addIdToImageMapping(
                    RESOURCE_REFRESH,
                    ResourceBuilders.ImageResource.Builder()
                        .setAndroidResourceByResId(
                            ResourceBuilders.AndroidImageResourceByResId.Builder()
                                .setResourceId(R.drawable.ic_refresh)
                                .build(),
                        ).build(),
                )
                .build()
        }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    /**
     * Retrieves the last known location from the device's location providers.
     * Tries GPS first, then falls back to network and passive providers.
     * Returns null if location permission is not granted or no cached fix is available.
     */
    private fun getCurrentWatchLocation(): Location? {
        val locationManager = getSystemService<LocationManager>() ?: return null
        return try {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)
        } catch (e: SecurityException) {
            Timber.e(e, "Location permission not granted for compass tile")
            null
        }
    }

    /**
     * Fetches entities from Home Assistant and returns the nearest navigable locations sorted
     * by distance. Uses [toNearbyLocation] for filtering and classification logic.
     */
    private suspend fun getNearbyLocations(currentLocation: Location): List<NearbyLocation> {
        val entities = serverManager.integrationRepository().getEntities() ?: return emptyList()
        return entities
            .mapNotNull { entity ->
                val lat = (entity.attributes["latitude"] as? Number)?.toDouble()
                    ?: return@mapNotNull null
                val lon = (entity.attributes["longitude"] as? Number)?.toDouble()
                    ?: return@mapNotNull null
                val target = Location("").apply {
                    latitude = lat
                    longitude = lon
                }
                entity.toNearbyLocation(
                    distanceMeters = currentLocation.distanceTo(target),
                    bearing = currentLocation.bearingTo(target),
                )
            }
            .sortedBy { it.distanceMeters }
            .take(MAX_NEARBY_LOCATIONS)
    }

    private fun compassTimeline(
        currentLocation: Location?,
        nearbyLocations: List<NearbyLocation>,
    ): Timeline = Timeline.fromLayoutElement(
        LayoutElementBuilders.Box.Builder().apply {
            addContent(buildContentColumn(currentLocation, nearbyLocations))
            addContent(buildTitleArc())
            addContent(getRefreshButton())
            setModifiers(getRefreshModifiers())
        }.build(),
    )

    private fun buildContentColumn(
        currentLocation: Location?,
        nearbyLocations: List<NearbyLocation>,
    ): LayoutElement = LayoutElementBuilders.Column.Builder().apply {
        when {
            currentLocation == null -> addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(getString(commonR.string.compass_tile_no_location))
                    .setMaxLines(3)
                    .build(),
            )
            nearbyLocations.isEmpty() -> addContent(
                LayoutElementBuilders.Text.Builder()
                    .setText(getString(commonR.string.compass_tile_no_locations_found))
                    .setMaxLines(3)
                    .build(),
            )
            else -> nearbyLocations.forEach { location ->
                addContent(buildLocationRow(location))
            }
        }
    }.build()

    private fun buildTitleArc(): LayoutElement = LayoutElementBuilders.Arc.Builder()
        .setAnchorAngle(DimensionBuilders.DegreesProp.Builder(0f).build())
        .setAnchorType(LayoutElementBuilders.ARC_ANCHOR_CENTER)
        .addContent(
            LayoutElementBuilders.ArcText.Builder()
                .setText(getString(commonR.string.compass_tile_title))
                .setFontStyle(
                    LayoutElementBuilders.FontStyle.Builder()
                        .setSize(DimensionBuilders.sp(14f))
                        .build(),
                )
                .build(),
        )
        .build()

    private fun buildLocationRow(location: NearbyLocation): LayoutElement {
        val arrow = bearingToArrow(location.bearing)
        val distance = formatDistance(location.distanceMeters)
        return LayoutElementBuilders.Text.Builder()
            .setText("$arrow  ${location.name}  $distance")
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setSize(DimensionBuilders.sp(13f))
                    .build(),
            )
            .build()
    }
}
