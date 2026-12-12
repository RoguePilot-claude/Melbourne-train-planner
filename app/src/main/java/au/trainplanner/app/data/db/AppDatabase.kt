package au.trainplanner.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        StopEntity::class, RouteEntity::class, TripEntity::class, StopTimeEntity::class,
        CalendarEntity::class, CalendarDateEntity::class, TransferEntity::class, FeedInfoEntity::class,
        ShapePointEntity::class,
    ],
    // 3: line colours and track shapes for the map. Older data is dropped (download again).
    // 4: platform numbers. Kept from 3 (the column starts empty until the next download).
    version = 4,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun gtfsDao(): GtfsDao

    companion object {
        private val ADD_PLATFORMS = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE stops ADD COLUMN platformCode TEXT")
            }
        }

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "gtfs.db")
                // The data is a cache of the public timetable, so a schema change can just rebuild it.
                .addMigrations(ADD_PLATFORMS)
                .fallbackToDestructiveMigration()
                .build()
    }
}
