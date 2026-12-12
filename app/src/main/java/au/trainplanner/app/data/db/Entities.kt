package au.trainplanner.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Raw GTFS rows, kept close to the files so a fresh weekly import is a straight replace.

@Entity(tableName = "stops")
data class StopEntity(
    @PrimaryKey val id: String,
    val name: String,
    val lat: Double?,
    val lon: Double?,
    val locationType: Int,
    val parentStation: String?,
    val platformCode: String? = null,
)

@Entity(tableName = "routes")
data class RouteEntity(
    @PrimaryKey val id: String,
    val shortName: String,
    val longName: String,
    val type: Int,
    /** route_color, such as "34ACE1", for the map. */
    val color: String? = null,
)

@Entity(tableName = "trips", indices = [Index("serviceId")])
data class TripEntity(
    @PrimaryKey val id: String,
    val routeId: String,
    val serviceId: String,
    val headsign: String,
    val directionId: Int?,
)

@Entity(tableName = "stop_times", primaryKeys = ["tripId", "sequence"])
data class StopTimeEntity(
    val tripId: String,
    val sequence: Int,
    val stopId: String,
    val arrival: Int,
    val departure: Int,
)

@Entity(tableName = "calendar")
data class CalendarEntity(
    @PrimaryKey val serviceId: String,
    /** Bit 0 = Monday ... bit 6 = Sunday. */
    val dayMask: Int,
    val startEpochDay: Long,
    val endEpochDay: Long,
)

@Entity(tableName = "calendar_dates", primaryKeys = ["serviceId", "epochDay"])
data class CalendarDateEntity(
    val serviceId: String,
    val epochDay: Long,
    val added: Boolean,
)

// Not keyed on the stop pair: the Victorian feed has thousands of trip-to-trip rows at the
// same Town Hall platform (Metro Tunnel trains carrying on as another line).
@Entity(tableName = "transfers")
data class TransferEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val fromStop: String,
    val toStop: String,
    val type: Int,
    val minSeconds: Int?,
    val fromTrip: String? = null,
    val toTrip: String? = null,
)

/** A point of a simplified track shape (see GtfsReader), for drawing journeys on the map. */
@Entity(tableName = "shape_points", primaryKeys = ["shape", "seq"])
data class ShapePointEntity(
    val shape: Int,
    val seq: Int,
    val lat: Double,
    val lon: Double,
)

/** One row describing the last successful import, shown on screen. */
@Entity(tableName = "feed_info")
data class FeedInfoEntity(
    @PrimaryKey val id: Int = 0,
    val importedAtMillis: Long,
    val source: String,
    val stopTimeCount: Long,
    val firstDayEpoch: Long?,
    val lastDayEpoch: Long?,
)
