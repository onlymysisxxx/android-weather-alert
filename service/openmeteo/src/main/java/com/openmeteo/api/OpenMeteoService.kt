package com.openmeteo.api

import com.openmeteo.api.OpenMeteo.Contexts
import com.openmeteo.api.common.Response
import com.openmeteo.api.common.time.Timezone
import com.openmeteo.api.common.units.PrecipitationUnit
import com.openmeteo.api.common.units.TemperatureUnit
import com.openmeteo.api.model.OpenMeteoForecastResponse
import dev.hossain.weatheralert.datamodel.AppForecastData
import dev.hossain.weatheralert.datamodel.CUMULATIVE_DATA_HOURS_24
import dev.hossain.weatheralert.datamodel.Rain
import dev.hossain.weatheralert.datamodel.Snow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

/**
 * Service to interact with OpenMeteo API.
 *
 * - https://open-meteo.com/en/features
 * - https://open-meteo.com/en/docs to try API.
 */
interface OpenMeteoService {
    suspend fun getWeatherForecast(
        latitude: Float,
        longitude: Float,
    ): OpenMeteoForecastResponse
}

class OpenMeteoServiceImpl constructor() : OpenMeteoService {
    @OptIn(Response.ExperimentalGluedUnitTimeStepValues::class)
    override suspend fun getWeatherForecast(
        latitude: Float,
        longitude: Float,
    ): OpenMeteoForecastResponse =
        withContext(Dispatchers.IO) {
            val om =
                OpenMeteo(
                    latitude = latitude,
                    longitude = longitude,
                    apikey = null,
                    contexts = Contexts(),
                )

            val forecast: Forecast.Response =
                om
                    .forecast {
                        hourly =
                            Forecast.Hourly {
                                listOf(snowfall, snowDepth, rain)
                            }
                        daily =
                            Forecast.Daily {
                                listOf(snowfallSum, rainSum)
                            }
                        forecastDays = 3
                        temperatureUnit = TemperatureUnit.Celsius
                        precipitationUnit = PrecipitationUnit.Millimeters
                        timezone = Timezone.auto
                    }.getOrThrow()

            val currentTimestamp = System.currentTimeMillis()
            var dailyCumulativeSnow = 0.0
            var nextDaySnow = 0.0
            var dailyCumulativeRain = 0.0
            var nextDayRain = 0.0
            var hourlyData: List<dev.hossain.weatheralert.datamodel.HourlyPrecipitation> = emptyList()
            Forecast.Daily.run {
                forecast.daily.getValue(snowfallSum).run {
                    nextDaySnow = values.values.drop(1).firstOrNull() ?: values.values.firstOrNull() ?: 0.0
                }
                forecast.daily.getValue(rainSum).run {
                    nextDayRain = values.values.drop(1).firstOrNull() ?: values.values.firstOrNull() ?: 0.0
                }
            }
            Forecast.Hourly.run {
                val hourlySnowValues =
                    forecast.hourly
                        .getValue(snowfall)
                        .values
                        .filterKeys { it.time > currentTimestamp }
                val hourlyRainValues =
                    forecast.hourly
                        .getValue(rain)
                        .values
                        .filterKeys { it.time > currentTimestamp }

                hourlySnowValues.values
                    .mapNotNull { it }
                    .take(CUMULATIVE_DATA_HOURS_24)
                    .forEach { v ->
                        dailyCumulativeSnow += v
                    }

                hourlyRainValues.values
                    .mapNotNull { it }
                    .take(CUMULATIVE_DATA_HOURS_24)
                    .forEach { v ->
                        dailyCumulativeRain += v
                    }

                hourlyData =
                    hourlySnowValues.map { entry ->
                        val rainMm = hourlyRainValues[entry.key] ?: 0.0
                        dev.hossain.weatheralert.datamodel.HourlyPrecipitation(
                            // ISO-8601 date-time string.
                            isoDateTime =
                                Instant
                                    .ofEpochMilli(entry.key.time)
                                    .atZone(ZoneId.systemDefault())
                                    .toOffsetDateTime()
                                    .toString(),
                            // Snowfall from Open-Meteo is in cm, convert to mm
                            snow = (entry.value ?: 0.0) * 10,
                            // Rain from Open-Meteo is already in mm (precipitationUnit = Millimeters)
                            rain = rainMm,
                        )
                    }

                forecast.hourly.getValue(snowDepth).run {
                    // This data is not used in the app.
                }
            }
            OpenMeteoForecastResponse(
                appForecastData =
                    AppForecastData(
                        latitude = latitude.toDouble(),
                        longitude = longitude.toDouble(),
                        snow =
                            Snow(
                                // Snowfall from Open-Meteo is in cm, convert to mm
                                dailyCumulativeSnow = dailyCumulativeSnow * 10,
                                nextDaySnow = nextDaySnow * 10,
                                weeklyCumulativeSnow = 0.0,
                            ),
                        rain =
                            Rain(
                                // Rain from Open-Meteo is already in mm
                                dailyCumulativeRain = dailyCumulativeRain,
                                nextDayRain = nextDayRain,
                                weeklyCumulativeRain = 0.0,
                            ),
                        hourlyPrecipitation = hourlyData,
                    ),
            )
        }
}
