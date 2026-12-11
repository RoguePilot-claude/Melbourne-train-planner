package au.trainplanner.app.data.realtime

import au.trainplanner.app.BuildConfig
import com.google.transit.realtime.GtfsRealtime.FeedMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Phase 2: live delays from the Transport Victoria GTFS Realtime "Trip Updates - Metro Train"
 * feed. Not wired into the planner yet.
 *
 * The portal asks for the API key in a request header named KeyID and allows 24 calls a
 * minute. The key and the feed address come from local.properties (see README.md), so
 * nothing secret is in the source code.
 */
class RealtimeClient(private val http: OkHttpClient = OkHttpClient()) {

    val isConfigured: Boolean
        get() = BuildConfig.TRANSPORT_VIC_API_KEY.isNotBlank() && BuildConfig.GTFSR_TRIP_UPDATES_URL.isNotBlank()

    /** Returns trip_id to the latest known delay in seconds. */
    suspend fun tripDelays(): Map<String, Int> = withContext(Dispatchers.IO) {
        check(isConfigured) { "Add transportVicApiKey and gtfsrTripUpdatesUrl to local.properties" }
        val request = Request.Builder()
            .url(BuildConfig.GTFSR_TRIP_UPDATES_URL)
            .header("KeyID", BuildConfig.TRANSPORT_VIC_API_KEY)
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Realtime feed: HTTP ${response.code}")
            val feed = FeedMessage.parseFrom(response.body!!.byteStream())
            buildMap {
                for (entity in feed.entityList) {
                    if (!entity.hasTripUpdate()) continue
                    val tu = entity.tripUpdate
                    val delay = tu.stopTimeUpdateList.lastOrNull { it.hasArrival() && it.arrival.hasDelay() }
                        ?.arrival?.delay
                        ?: if (tu.hasDelay()) tu.delay else continue
                    put(tu.trip.tripId, delay)
                }
            }
        }
    }
}
