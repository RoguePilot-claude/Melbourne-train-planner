package au.trainplanner.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        StopEntity::class, RouteEntity::class, TripEntity::class, StopTimeEntity::class,
        CalendarEntity::class, CalendarDateEntity::class, TransferEntity::class, FeedInfoEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun gtfsDao(): GtfsDao

    companion object {
        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "gtfs.db")
                // The data is a cache of the public timetable, so a schema change can just rebuild it.
                .fallbackToDestructiveMigration()
                .build()
    }
}
