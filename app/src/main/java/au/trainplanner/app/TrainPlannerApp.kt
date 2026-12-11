package au.trainplanner.app

import android.app.Application
import au.trainplanner.app.data.TimetableRepository
import au.trainplanner.app.data.db.AppDatabase
import au.trainplanner.app.data.importer.GtfsImporter

/** Simple manual wiring; swap for Hilt if the app grows. */
class TrainPlannerApp : Application() {
    val database: AppDatabase by lazy { AppDatabase.create(this) }
    val repository: TimetableRepository by lazy { TimetableRepository(this, database) }
    val importer: GtfsImporter by lazy { GtfsImporter(this, database) }
}
