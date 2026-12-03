package edu.ftnhs.weather_manager.service;

import tools.jackson.databind.ObjectMapper;
import edu.ftnhs.weather_manager.dto.OpenMeteoResponse;
import edu.ftnhs.weather_manager.entity.LearningStatusLog;
import edu.ftnhs.weather_manager.entity.WeatherLog;
import edu.ftnhs.weather_manager.repository.LearningStatusLogRepository;
import edu.ftnhs.weather_manager.repository.WeatherLogRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpClientErrorException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

@Service
public class WeatherDecisionEngine {

    private static final Logger log = LoggerFactory.getLogger(WeatherDecisionEngine.class);
    private final WeatherApiClient weatherApiClient;
    private final WeatherLogRepository weatherLogRepository;
    private final LearningStatusLogRepository learningStatusLogRepository;
    private final PushNotificationService pushNotificationService;
    private final ObjectMapper objectMapper;

    // Feature toggle for cron jobs. Defaults to true for production (Render).
    @Value("${weather.cron.enabled:true}")
    private boolean isCronEnabled;

    public WeatherDecisionEngine(WeatherLogRepository weatherLogRepository, 
                                 LearningStatusLogRepository learningStatusLogRepository,
                                 PushNotificationService pushNotificationService,
                                 WeatherApiClient weatherApiClient,
                                 ObjectMapper objectMapper) {
        this.weatherLogRepository = weatherLogRepository;
        this.learningStatusLogRepository = learningStatusLogRepository;
        this.pushNotificationService = pushNotificationService;
        this.weatherApiClient = weatherApiClient;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void initializeStartupCheck() {
        if (!isCronEnabled) {
            log.info("Automated weather synchronization is DISABLED locally. Skipping startup check.");
            return;
        }

        try {
            ZoneId phZone = ZoneId.of("Asia/Manila");
            OffsetDateTime now = OffsetDateTime.now(phZone);
            WeatherLog latestLog = weatherLogRepository.findTopByOrderByTimestampDesc();

            if (latestLog == null || latestLog.getTimestamp() == null) {
                log.info("No previous weather log found on startup. Executing initial weather check immediately...");
                fetchWeatherAndEvaluateStatus();
            } else {
                Duration duration = Duration.between(latestLog.getTimestamp(), now);
                long elapsedMinutes = duration.toMinutes();

                if (elapsedMinutes >= 10) {
                    log.info("Last check was {} minutes ago (>= 10 mins). Executing weather check immediately...", elapsedMinutes);
                    fetchWeatherAndEvaluateStatus();
                } else {
                    long remainingSeconds = (10 * 60) - duration.getSeconds();
                    log.info("Last check was {} minutes ago. Next check expected in approx {} seconds.", 
                            elapsedMinutes, remainingSeconds);
                }
            }
        } catch (Exception e) {
            log.error("Error during startup weather synchronization check: ", e);
        }
    }

    // Executes precisely at exactly :00, :10, :20, :30, :40, and :50 of every hour in Manila time
    @Scheduled(cron = "0 0/10 * * * ?", zone = "Asia/Manila")
    public void scheduledWeatherCheck() {
        if (!isCronEnabled) {
            return; // Silently skip the scheduled run if disabled
        }
        
        log.info("Executing cron-aligned 10-minute weather check...");
        fetchWeatherAndEvaluateStatus();
    }

    @Transactional
    public void fetchWeatherAndEvaluateStatus() {
        fetchWeatherAndEvaluateStatus(false);
    }

    @Transactional
    public void fetchWeatherManually() {
        fetchWeatherAndEvaluateStatus(true);
    }

    private void fetchWeatherAndEvaluateStatus(boolean manual) {
        try {
            OpenMeteoResponse response = weatherApiClient.fetch(manual);
            if (response == null) {
                log.debug("Weather request skipped or unavailable; retaining existing readings.");
                return;
            }

            if (response != null && response.current() != null) {
                var cur = response.current();

                double precipitation = cur.precipitation() != null ? cur.precipitation() : 0.0;
                double temperature = cur.temperature2m() != null ? cur.temperature2m() : 0.0;
                double windSpeed = cur.windSpeed10m() != null ? cur.windSpeed10m() : 0.0;
                double humidity = cur.relativeHumidity2m() != null ? cur.relativeHumidity2m() : 0.0;
                int cloudCover = cur.cloudCover() != null ? cur.cloudCover() : 0;
                double pressure = cur.pressureMsl() != null ? cur.pressureMsl() : 0.0;
                double visibility = cur.visibility() != null ? cur.visibility() : 0.0;
                double uvIndex = cur.uvIndex() != null ? cur.uvIndex() : 0.0;
                double precipProb = cur.precipitationProbability() != null ? cur.precipitationProbability().doubleValue() : 0.0;
                String weatherCondition = mapWeatherCode(cur.weatherCode());

                log.info("Current Weather -> Precip: {} mm/hr, Temp: {} °C, Wind: {} km/h, Humidity: {}%, Condition: {}", 
                         precipitation, temperature, windSpeed, humidity, weatherCondition);

                WeatherLog logEntry = new WeatherLog();
                logEntry.setTimestamp(OffsetDateTime.now(ZoneId.of("Asia/Manila")));
                logEntry.setLocation("Fermin Tayabas National High School");
                logEntry.setPrecipitationMm(precipitation);
                logEntry.setTemperature(temperature);
                logEntry.setWindSpeed(windSpeed);
                logEntry.setHumidity(humidity);
                logEntry.setCloudCover(cloudCover);
                logEntry.setPressure(pressure);
                logEntry.setVisibility(visibility);
                logEntry.setUvIndex(uvIndex);
                logEntry.setPrecipitationProbability(precipProb);
                logEntry.setSource("Open-Meteo API");
                logEntry.setWeatherCondition(weatherCondition);
                
                weatherLogRepository.save(logEntry);
                log.info("Weather log saved successfully to Supabase with all fields populated.");

                // Auto-delete weather logs older than 1 week (7 days)
                try {
                    OffsetDateTime cutoff = logEntry.getTimestamp().minusDays(7);
                    weatherLogRepository.deleteByTimestampBefore(cutoff);
                    log.info("Auto-cleanup: Purged historical weather logs older than {}", cutoff);
                } catch (Exception e) {
                    log.error("Failed to auto-delete old weather logs: ", e);
                }

                evaluateAndSaveLearningStatus(precipitation, windSpeed);

                // Auto-delete learning status logs older than 1 week (7 days)
                try {
                    LocalDate statusCutoff = LocalDate.now(ZoneId.of("Asia/Manila")).minusDays(7);
                    learningStatusLogRepository.deleteByTargetDateBefore(statusCutoff);
                    log.info("Auto-cleanup: Purged learning status logs older than target date {}", statusCutoff);
                } catch (Exception e) {
                    log.error("Failed to auto-delete old learning status logs: ", e);
                }
            }
        } catch (HttpClientErrorException.TooManyRequests e) {
            log.warn("Open-Meteo API rate limit reached (429 Too Many Requests). Skipping this check and using existing cached data.");
        } catch (Exception e) {
            log.error("Failed to fetch weather data or save to DB: ", e);
        }
    }

    private String mapWeatherCode(Integer code) {
        if (code == null) return "Clear";
        return switch (code) {
            case 0 -> "Clear Sky";
            case 1, 2, 3 -> "Partly Cloudy";
            case 45, 48 -> "Foggy";
            case 51, 53, 55, 56, 57 -> "Drizzle";
            case 61, 63, 65, 66, 67 -> "Rain / Showers";
            case 71, 73, 75, 77 -> "Snow";
            case 80, 81, 82 -> "Rain Showers";
            case 95, 96, 99 -> "Thunderstorm";
            default -> "Clear";
        };
    }

    private void evaluateAndSaveLearningStatus(double rainMm, double windSpeed) {
        ZoneId phZone = ZoneId.of("Asia/Manila");
        LocalDate today = LocalDate.now(phZone);

        Optional<LearningStatusLog> existing = learningStatusLogRepository.findTopByTargetDateOrderByCreatedAtDesc(today);
        if (existing.isPresent() && Boolean.FALSE.equals(existing.get().getAutomatedBySystem())) {
            log.info("Manual override active for today. Skipping automated status update.");
            return;
        }

        // Default to HAYO (Continue)
        String mode = "IN_PERSON";
        String risk = "LOW";
        int confidence = 95;
        String reason = "Hayo (Continue): Clear skies or manageable weather. Standard classroom instruction proceeds.";

        // 1. Check for HINTO (Stop)
        if (rainMm > 15.0 || windSpeed > 60.0) {
            mode = "SUSPENDED";
            risk = "HIGH";
            confidence = 98;
            reason = "Hinto (Stop): Severe weather detected. Complete operational halt. Focus entirely on survival and safety.";
        } 
        // 2. Check for HINAY (Ease-in)
        else if (rainMm >= 7.5 || windSpeed >= 40.0) {
            mode = "MODULAR";
            risk = "MODERATE";
            confidence = 95;
            reason = "Hinay (Ease-in): Mild weather disruptions detected. Shift to Alternative Delivery Modes (ADM) with relaxed deadlines.";
        } 
        // 3. Check for HINGA (Check-in) - Triggered if yesterday was Suspended but today is clear
        else {
            LocalDate yesterday = today.minusDays(1);
            Optional<LearningStatusLog> yesterdayLog = learningStatusLogRepository.findTopByTargetDateOrderByCreatedAtDesc(yesterday);
            
            if (yesterdayLog.isPresent() && "SUSPENDED".equals(yesterdayLog.get().getStatus())) {
                mode = "CHECK_IN";
                risk = "LOW";
                confidence = 90;
                reason = "Hinga (Check-in): Aftermath of severe weather. Academics take a back seat. Focus on Psychological First Aid (PFA) and well-being checks.";
            }
        }

        LearningStatusLog statusLog = new LearningStatusLog();
        statusLog.setTargetDate(today);
        statusLog.setStatus(mode);
        statusLog.setAutomatedBySystem(true);
        statusLog.setReason(reason);
        statusLog.setRiskLevel(risk);
        statusLog.setConfidenceScore(BigDecimal.valueOf(confidence));
        statusLog.setRainfallUsed(rainMm);
        statusLog.setWindUsed(windSpeed);
        statusLog.setCreatedAt(OffsetDateTime.now(phZone));

        learningStatusLogRepository.save(statusLog);
        log.info("DepEd 4H status evaluated: Mode = {}, Risk = {}", mode, risk);

        // Automatically trigger push notification broadcast if weather requires advisory/suspension
        if (!"IN_PERSON".equalsIgnoreCase(mode) && !"CHECK_IN".equalsIgnoreCase(mode)) {
            try {
                String title = "FTNHS Weather Alert: " + mode;
                String body = String.format("Risk: %s | Rain: %.1f mm/hr. %s", risk, rainMm, reason);
                String payload = objectMapper.writeValueAsString(Map.of(
                        "title", title,
                        "body", body,
                        "url", "/"
                ));
                
                pushNotificationService.sendNotificationToAll(payload);
                log.info("Automated push broadcast triggered for mode: {}", mode);
            } catch (Exception e) {
                log.error("Failed to send automated push broadcast: ", e);
            }
        }
    }
}
