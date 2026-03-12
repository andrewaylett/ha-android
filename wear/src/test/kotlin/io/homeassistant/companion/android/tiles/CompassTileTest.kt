package io.homeassistant.companion.android.tiles

import io.homeassistant.companion.android.common.data.integration.Entity
import io.homeassistant.companion.android.testing.unit.ConsoleLogExtension
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

@ExtendWith(ConsoleLogExtension::class)
class CompassTileTest {

    private val baseDateTime = LocalDateTime.of(2024, 1, 1, 12, 0, 0)

    private fun createEntity(
        entityId: String,
        state: String = "zoning",
        attributes: Map<String, Any?> = emptyMap(),
    ) = Entity(
        entityId = entityId,
        state = state,
        attributes = attributes,
        lastChanged = baseDateTime,
        lastUpdated = baseDateTime,
    )

    @Nested
    inner class BearingToArrow {

        @ParameterizedTest(name = "bearing={0} -> arrow={1}")
        @CsvSource(
            "0.0,    ↑",   // exact North
            "22.4,   ↑",   // just before NE boundary
            "22.5,   ↗",   // exactly NE start
            "45.0,   ↗",   // midpoint NE
            "67.4,   ↗",   // just before E boundary
            "67.5,   →",   // exactly E start
            "90.0,   →",   // midpoint E
            "112.4,  →",   // just before SE boundary
            "112.5,  ↘",   // exactly SE start
            "135.0,  ↘",   // midpoint SE
            "157.4,  ↘",   // just before S boundary
            "157.5,  ↓",   // exactly S start
            "180.0,  ↓",   // midpoint S
            "202.4,  ↓",   // just before SW boundary
            "202.5,  ↙",   // exactly SW start
            "225.0,  ↙",   // midpoint SW
            "247.4,  ↙",   // just before W boundary
            "247.5,  ←",   // exactly W start
            "270.0,  ←",   // midpoint W
            "292.4,  ←",   // just before NW boundary
            "292.5,  ↖",   // exactly NW start
            "315.0,  ↖",   // midpoint NW
            "337.4,  ↖",   // just before N boundary
            "337.5,  ↑",   // exactly N start (wraps)
            "360.0,  ↑",   // full circle = North
        )
        fun `Given a bearing angle when converting to arrow then correct arrow is returned`(
            bearing: Float,
            expected: String,
        ) {
            assertEquals(expected, bearingToArrow(bearing))
        }

        @Test
        fun `Given a negative bearing when converting to arrow then it is normalized correctly`() {
            // -90° (West) should normalize to 270°
            assertEquals("←", bearingToArrow(-90f))
        }
    }

    @Nested
    inner class FormatDistance {

        @ParameterizedTest(name = "distanceMeters={0} -> formatted={1}")
        @CsvSource(
            "0.0,      0 m",
            "1.0,      1 m",
            "50.0,     50 m",
            "340.0,    340 m",
            "999.0,    999 m",
            "999.9,    999 m",
            "1000.0,   1.0 km",
            "1500.0,   1.5 km",
            "1234.5,   1.2 km",
            "9999.0,   10.0 km",
            "12345.0,  12.3 km",
        )
        fun `Given a distance in meters when formatting then correct string is returned`(
            distanceMeters: Float,
            expected: String,
        ) {
            assertEquals(expected, formatDistance(distanceMeters))
        }
    }

    @Nested
    inner class ToNearbyLocation {

        @Nested
        inner class ZoneEntities {

            @Test
            fun `Given a zone with coordinates when converting then NearbyLocation is returned`() {
                val entity = createEntity(
                    entityId = "zone.home",
                    attributes = mapOf(
                        "friendly_name" to "Home",
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                        "radius" to 100,
                    ),
                )

                val result = entity.toNearbyLocation(distanceMeters = 500f, bearing = 45f)

                assertNotNull(result)
                assertEquals("Home", result!!.name)
                assertEquals(500f, result.distanceMeters)
                assertEquals(45f, result.bearing)
            }

            @Test
            fun `Given a passive zone when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "zone.home",
                    attributes = mapOf(
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                        "passive" to true,
                    ),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 500f, bearing = 45f))
            }

            @Test
            fun `Given a zone without latitude when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "zone.home",
                    attributes = mapOf("longitude" to -0.1),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 500f, bearing = 45f))
            }

            @Test
            fun `Given a zone without longitude when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "zone.home",
                    attributes = mapOf("latitude" to 51.5),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 500f, bearing = 45f))
            }

            @Test
            fun `Given a zone with a name longer than maxNameLength when converting then name is truncated`() {
                val entity = createEntity(
                    entityId = "zone.long_name",
                    attributes = mapOf(
                        "friendly_name" to "Very Long Location Name",
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                val result = entity.toNearbyLocation(
                    distanceMeters = 500f,
                    bearing = 45f,
                    maxNameLength = 8,
                )

                assertEquals("Very Lon", result!!.name)
            }

            @Test
            fun `Given a zone with passive set to false when converting then NearbyLocation is returned`() {
                val entity = createEntity(
                    entityId = "zone.work",
                    attributes = mapOf(
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                        "passive" to false,
                    ),
                )

                assertNotNull(entity.toNearbyLocation(distanceMeters = 1000f, bearing = 90f))
            }
        }

        @Nested
        inner class DeviceTrackerEntities {

            @Test
            fun `Given a device_tracker farther than threshold when converting then NearbyLocation is returned`() {
                val entity = createEntity(
                    entityId = "device_tracker.car",
                    attributes = mapOf(
                        "friendly_name" to "Car",
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                val result = entity.toNearbyLocation(
                    distanceMeters = COMPASS_TILE_SAME_LOCATION_THRESHOLD_METERS + 1f,
                    bearing = 180f,
                )

                assertNotNull(result)
                assertEquals("Car", result!!.name)
            }

            @Test
            fun `Given a device_tracker within threshold when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "device_tracker.my_phone",
                    attributes = mapOf(
                        "friendly_name" to "My Phone",
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                assertNull(
                    entity.toNearbyLocation(
                        distanceMeters = COMPASS_TILE_SAME_LOCATION_THRESHOLD_METERS,
                        bearing = 0f,
                    ),
                )
            }

            @Test
            fun `Given a device_tracker exactly at threshold when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "device_tracker.my_phone",
                    attributes = mapOf(
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                assertNull(
                    entity.toNearbyLocation(
                        distanceMeters = COMPASS_TILE_SAME_LOCATION_THRESHOLD_METERS,
                        bearing = 0f,
                    ),
                )
            }

            @Test
            fun `Given a device_tracker without coordinates when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "device_tracker.my_phone",
                    state = "home",
                    attributes = mapOf("friendly_name" to "My Phone"),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 500f, bearing = 0f))
            }
        }

        @Nested
        inner class PersonEntities {

            @Test
            fun `Given a person with coordinates farther than threshold when converting then NearbyLocation is returned`() {
                val entity = createEntity(
                    entityId = "person.family_member",
                    attributes = mapOf(
                        "friendly_name" to "Family",
                        "latitude" to 48.8,
                        "longitude" to 2.3,
                    ),
                )

                val result = entity.toNearbyLocation(
                    distanceMeters = 200f,
                    bearing = 270f,
                )

                assertNotNull(result)
                assertEquals("Family", result!!.name)
            }

            @Test
            fun `Given a person within threshold when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "person.self",
                    attributes = mapOf(
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 10f, bearing = 0f))
            }
        }

        @Nested
        inner class UnsupportedEntityTypes {

            @Test
            fun `Given a light entity when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "light.living_room",
                    attributes = mapOf(
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 500f, bearing = 90f))
            }

            @Test
            fun `Given a sensor entity when converting then null is returned`() {
                val entity = createEntity(
                    entityId = "sensor.temperature",
                    attributes = mapOf(
                        "latitude" to 51.5,
                        "longitude" to -0.1,
                    ),
                )

                assertNull(entity.toNearbyLocation(distanceMeters = 500f, bearing = 90f))
            }
        }
    }
}
