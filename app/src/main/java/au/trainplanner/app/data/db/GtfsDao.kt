package au.trainplanner.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * Blocking DAO calls: the importer streams millions of rows inside one transaction on a
 * background thread, and the repository loads a day's data on Dispatchers.IO.
 */
@Dao
interface GtfsDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertStops(rows: List<StopEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertRoutes(rows: List<RouteEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertTrips(rows: List<TripEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertStopTimes(rows: List<StopTimeEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertCalendars(rows: List<CalendarEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertCalendarDates(rows: List<CalendarDateEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertTransfers(rows: List<TransferEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertShapePoints(rows: List<ShapePointEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun insertFeedInfo(row: FeedInfoEntity)

    @Query("DELETE FROM stops") fun clearStops()
    @Query("DELETE FROM routes") fun clearRoutes()
    @Query("DELETE FROM trips") fun clearTrips()
    @Query("DELETE FROM stop_times") fun clearStopTimes()
    @Query("DELETE FROM calendar") fun clearCalendars()
    @Query("DELETE FROM calendar_dates") fun clearCalendarDates()
    @Query("DELETE FROM transfers") fun clearTransfers()
    @Query("DELETE FROM shape_points") fun clearShapePoints()

    @Query("SELECT * FROM stops") fun allStops(): List<StopEntity>
    @Query("SELECT * FROM routes") fun allRoutes(): List<RouteEntity>
    @Query("SELECT * FROM calendar") fun allCalendars(): List<CalendarEntity>
    @Query("SELECT * FROM calendar_dates") fun allCalendarDates(): List<CalendarDateEntity>
    @Query("SELECT * FROM transfers") fun allTransfers(): List<TransferEntity>
    @Query("SELECT * FROM feed_info WHERE id = 0") fun feedInfo(): FeedInfoEntity?
    @Query("SELECT * FROM shape_points ORDER BY shape, seq") fun allShapePoints(): List<ShapePointEntity>

    @Query("SELECT * FROM trips WHERE serviceId IN (:serviceIds)")
    fun tripsForServices(serviceIds: List<String>): List<TripEntity>

    /** Call with at most ~500 ids at a time (SQLite limits bound parameters). */
    @Query("SELECT * FROM stop_times WHERE tripId IN (:tripIds)")
    fun stopTimesForTrips(tripIds: List<String>): List<StopTimeEntity>
}
