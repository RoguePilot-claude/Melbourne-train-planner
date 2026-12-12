package au.trainplanner.app.data.realtime

import android.util.Log
import au.trainplanner.routing.LiveFeed
import au.trainplanner.routing.LiveFeedReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Live delays, cancellations and service alerts from Transport Victoria's GTFS Realtime
 * metro train feeds.
 *
 * The feeds need the user's own free API key from the Transport Victoria Open Data portal.
 * They type it into the app, which keeps it in its private storage on the phone; it is
 * never in the source code or the APK. The portal allows about 20 calls a minute; the app
 * makes three (trip updates, service alerts and train positions) per refresh.
 */
class RealtimeClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    /** A refusal the user can act on, worded for the screen. */
    class LiveError(message: String) : IOException(message)

    suspend fun fetch(key: String): LiveFeed = withContext(Dispatchers.IO) {
        val fetchedAt = System.currentTimeMillis() / 1000
        var feed = LiveFeed(fetchedAt)
        for (url in listOf(LiveFeedReader.TRIP_UPDATES_URL, LiveFeedReader.SERVICE_ALERTS_URL)) {
            feed = with(LiveFeedReader) { feed + download(url, key, fetchedAt) }
        }
        // Train positions are only for the map, so delays still show if this one fails.
        try {
            feed = with(LiveFeedReader) { feed + download(LiveFeedReader.VEHICLE_POSITIONS_URL, key, fetchedAt) }
        } catch (e: LiveError) {
            Log.w(TAG, "Train positions: ${e.message}")
        }
        feed
    }

    private fun download(url: String, key: String, fetchedAt: Long): LiveFeed {
        val request = Request.Builder().url(url).apply {
            // The portal's pages name the header KeyID and its API description
            // Ocp-Apim-Subscription-Key, so send both.
            for (h in LiveFeedReader.KEY_HEADERS) header(h, key)
        }.build()
        val bytes = try {
            http.newCall(request).execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 -> throw LiveError(
                        "The live feed turned the API key down (HTTP ${response.code}). Check it with Change API key.",
                    )
                    response.code == 429 -> throw LiveError("Too many live requests just now. Try Refresh in a minute.")
                    !response.isSuccessful -> throw LiveError("The live feed had a problem (HTTP ${response.code}). Try Refresh later.")
                }
                val body = response.body ?: throw LiveError("The live feed sent nothing back.")
                if (body.contentLength() > MAX_BYTES) throw LiveError("The live feed sent more than expected.")
                body.bytes()
            }
        } catch (e: LiveError) {
            throw e
        } catch (e: IOException) {
            throw LiveError("Couldn't reach the live feed: ${e.message ?: e.javaClass.simpleName}")
        }
        return try {
            LiveFeedReader.read(bytes, fetchedAt)
        } catch (e: Exception) {
            throw LiveError("Couldn't read the live feed: ${e.message}")
        }
    }

    private companion object {
        const val MAX_BYTES = 32L shl 20
        const val TAG = "RealtimeClient"
    }
}
