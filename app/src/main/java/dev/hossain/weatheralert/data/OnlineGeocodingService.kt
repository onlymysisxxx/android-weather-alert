package dev.hossain.weatheralert.data

import dev.hossain.weatheralert.db.City
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.Locale

/**
 * Online geocoding service supporting worldwide cities, Chinese districts/counties,
 * and towns without requiring any API key.
 *
 * Uses Open-Meteo Geocoding API as primary source and falls back to OpenStreetMap
 * Nominatim for detailed administrative divisions (e.g. Chinese 区/县/镇).
 */
interface OnlineGeocodingService {
    suspend fun searchLocations(
        query: String,
        limit: Int = 15,
    ): List<City>
}

@ContributesBinding(AppScope::class)
@Inject
class OnlineGeocodingServiceImpl
    constructor(
        private val okHttpClient: OkHttpClient,
    ) : OnlineGeocodingService {
        override suspend fun searchLocations(
            query: String,
            limit: Int,
        ): List<City> =
            withContext(Dispatchers.IO) {
                val trimmed = query.trim()
                if (trimmed.isEmpty()) {
                    return@withContext emptyList()
                }

                val language = resolveSearchLanguage(trimmed)

                // 1. Primary: Open-Meteo Geocoding API (fast, free, no key required)
                val primaryResults = queryOpenMeteo(trimmed, limit, language)
                if (primaryResults.isNotEmpty()) {
                    return@withContext primaryResults
                }

                // 2. Retry Open-Meteo after stripping trailing Chinese admin suffixes (e.g. "海淀区" -> "海淀")
                val stripped = stripChineseAdminSuffix(trimmed)
                val strippedResults =
                    if (stripped != null && stripped != trimmed) {
                        queryOpenMeteo(stripped, limit, language)
                    } else {
                        emptyList()
                    }

                // 3. Fallback: OpenStreetMap Nominatim (excellent coverage for Chinese 区/县/街道)
                val nominatimResults = queryNominatim(trimmed, limit.coerceAtMost(10))

                return@withContext (nominatimResults + strippedResults).distinctBy {
                    "${it.cityName}_${"%.2f".format(Locale.US, it.lat)}_${"%.2f".format(Locale.US, it.lng)}"
                }
            }

        private fun queryOpenMeteo(
            name: String,
            limit: Int,
            language: String,
        ): List<City> =
            runCatching {
                val url =
                    HttpUrl
                        .Builder()
                        .scheme("https")
                        .host("geocoding-api.open-meteo.com")
                        .addPathSegments("v1/search")
                        .addQueryParameter("name", name)
                        .addQueryParameter("count", limit.toString())
                        .addQueryParameter("language", language)
                        .addQueryParameter("format", "json")
                        .build()

                val request = Request.Builder().url(url).get().build()
                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Timber.w("Open-Meteo geocoding HTTP %d for query=%s", response.code, name)
                        return@use emptyList()
                    }
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        return@use emptyList()
                    }
                    val json = JSONObject(body)
                    val results = json.optJSONArray("results") ?: return@use emptyList()
                    buildList {
                        for (i in 0 until results.length()) {
                            val item = results.optJSONObject(i) ?: continue
                            val geoId = item.optLong("id", -1L)
                            val placeName = item.optString("name", "").trim()
                            val lat = item.optDouble("latitude", Double.NaN)
                            val lng = item.optDouble("longitude", Double.NaN)
                            if (placeName.isEmpty() || lat.isNaN() || lng.isNaN()) continue

                            val countryCode = item.optString("country_code", "").uppercase(Locale.US)
                            val country = item.optString("country", countryCode)
                            val admin1 = item.optString("admin1", "").takeIf { it.isNotBlank() }
                            val admin2 = item.optString("admin2", "").takeIf { it.isNotBlank() }
                            val admin3 = item.optString("admin3", "").takeIf { it.isNotBlank() }
                            val regionLabel =
                                listOfNotNull(admin3, admin2, admin1)
                                    .distinct()
                                    .filter { it != placeName }
                                    .joinToString(", ")
                                    .ifBlank { admin1 ?: country }

                            val population =
                                if (item.has("population") && !item.isNull("population")) {
                                    item.optInt("population")
                                } else {
                                    null
                                }

                            val cityId =
                                if (geoId > 0L) {
                                    OPEN_METEO_CITY_ID_OFFSET + geoId
                                } else {
                                    generateDeterministicId(placeName, lat, lng)
                                }

                            add(
                                City(
                                    city = placeName,
                                    cityName = placeName,
                                    lat = lat,
                                    lng = lng,
                                    country = country,
                                    iso2 = countryCode,
                                    iso3 = countryCode,
                                    provStateName = regionLabel,
                                    capital = null,
                                    population = population,
                                    id = cityId,
                                ),
                            )
                        }
                    }
                }
            }.onFailure { error ->
                Timber.w(error, "Open-Meteo geocoding request failed for query=%s", name)
            }.getOrDefault(emptyList())

        private fun queryNominatim(
            query: String,
            limit: Int,
        ): List<City> =
            runCatching {
                val url =
                    HttpUrl
                        .Builder()
                        .scheme("https")
                        .host("nominatim.openstreetmap.org")
                        .addPathSegment("search")
                        .addQueryParameter("q", query)
                        .addQueryParameter("format", "json")
                        .addQueryParameter("addressdetails", "1")
                        .addQueryParameter("limit", limit.toString())
                        .addQueryParameter("accept-language", "zh-CN,en")
                        .build()

                val request =
                    Request
                        .Builder()
                        .url(url)
                        .header("User-Agent", NOMINATIM_USER_AGENT)
                        .get()
                        .build()

                okHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Timber.w("Nominatim geocoding HTTP %d for query=%s", response.code, query)
                        return@use emptyList()
                    }
                    val body = response.body?.string().orEmpty()
                    if (body.isBlank()) {
                        return@use emptyList()
                    }
                    val results = JSONArray(body)
                    buildList {
                        for (i in 0 until results.length()) {
                            val item = results.optJSONObject(i) ?: continue
                            val placeId = item.optLong("place_id", -1L)
                            val lat = item.optString("lat", "").toDoubleOrNull() ?: continue
                            val lng = item.optString("lon", "").toDoubleOrNull() ?: continue
                            val displayName = item.optString("display_name", "").trim()
                            val placeName =
                                item
                                    .optString("name", "")
                                    .trim()
                                    .ifEmpty { displayName.substringBefore(",").trim() }
                            if (placeName.isEmpty()) continue

                            val address = item.optJSONObject("address")
                            val country = address?.optString("country", "").orEmpty()
                            val countryCode = address?.optString("country_code", "").orEmpty().uppercase(Locale.US)
                            val state = address?.optString("state", "")?.takeIf { it.isNotBlank() }
                            val cityOrPrefecture =
                                address?.optString("city", "")?.takeIf { it.isNotBlank() && it != placeName }
                                    ?: address?.optString("county", "")?.takeIf { it.isNotBlank() && it != placeName }

                            val regionLabel =
                                listOfNotNull(cityOrPrefecture, state)
                                    .distinct()
                                    .joinToString(", ")
                                    .ifBlank {
                                        displayName
                                            .split(",")
                                            .drop(1)
                                            .take(2)
                                            .joinToString(", ") { it.trim() }
                                    }

                            val cityId =
                                if (placeId > 0L) {
                                    NOMINATIM_CITY_ID_OFFSET + placeId
                                } else {
                                    generateDeterministicId(placeName, lat, lng)
                                }

                            add(
                                City(
                                    city = placeName,
                                    cityName = placeName,
                                    lat = lat,
                                    lng = lng,
                                    country = country.ifBlank { countryCode },
                                    iso2 = countryCode,
                                    iso3 = countryCode,
                                    provStateName = regionLabel.ifBlank { null },
                                    capital = null,
                                    population = null,
                                    id = cityId,
                                ),
                            )
                        }
                    }
                }
            }.onFailure { error ->
                Timber.w(error, "Nominatim geocoding request failed for query=%s", query)
            }.getOrDefault(emptyList())

        private fun resolveSearchLanguage(query: String): String =
            if (query.any { it in '\u4E00'..'\u9FFF' }) {
                "zh"
            } else {
                Locale.getDefault().language.ifBlank { "en" }
            }

        private fun stripChineseAdminSuffix(query: String): String? {
            for (suffix in CHINESE_ADMIN_SUFFIXES) {
                if (query.endsWith(suffix) && query.length > suffix.length + 1) {
                    return query.removeSuffix(suffix)
                }
            }
            return null
        }

        private fun generateDeterministicId(
            name: String,
            lat: Double,
            lng: Double,
        ): Long {
            val hash = "${name}_${"%.4f".format(Locale.US, lat)}_${"%.4f".format(Locale.US, lng)}".hashCode().toLong()
            return CUSTOM_CITY_ID_OFFSET + (hash and 0x7FFFFFFFL)
        }

        companion object {
            private const val OPEN_METEO_CITY_ID_OFFSET = 9_000_000_000L
            private const val NOMINATIM_CITY_ID_OFFSET = 9_500_000_000L
            const val CUSTOM_CITY_ID_OFFSET = 8_000_000_000L
            private const val NOMINATIM_USER_AGENT = "WeatherAlertAndroid/2.19"

            private val CHINESE_ADMIN_SUFFIXES =
                listOf(
                    "特别行政区",
                    "自治区",
                    "自治州",
                    "自治县",
                    "新区",
                    "街道",
                    "区",
                    "县",
                    "市",
                    "省",
                    "旗",
                    "镇",
                )
        }
    }
