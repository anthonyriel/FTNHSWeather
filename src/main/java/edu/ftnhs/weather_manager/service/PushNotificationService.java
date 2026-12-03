package edu.ftnhs.weather_manager.service;

import edu.ftnhs.weather_manager.entity.NotificationLog;
import edu.ftnhs.weather_manager.entity.PushSubscription;
import edu.ftnhs.weather_manager.repository.NotificationLogRepository;
import edu.ftnhs.weather_manager.repository.PushSubscriptionRepository;
import jakarta.annotation.PostConstruct;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushService;
import org.apache.http.HttpResponse;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.Security;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.logging.Logger;

@Service
public class PushNotificationService {

    private static final Logger LOGGER = Logger.getLogger(PushNotificationService.class.getName());

    private final PushSubscriptionRepository subscriptionRepository;
    private final NotificationLogRepository notificationLogRepository;
    private final ObjectMapper objectMapper;

    @Value("${vapid.public.key}")
    private String vapidPublicKey;

    @Value("${vapid.private.key}")
    private String vapidPrivateKey;

    @Value("${vapid.subject}")
    private String vapidSubject;

    private PushService pushService;

    public PushNotificationService(PushSubscriptionRepository subscriptionRepository,
                                   NotificationLogRepository notificationLogRepository,
                                   ObjectMapper objectMapper) {
        this.subscriptionRepository = subscriptionRepository;
        this.notificationLogRepository = notificationLogRepository;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        try {
            String subject = (vapidSubject != null && !vapidSubject.trim().isEmpty())
                    ? vapidSubject.trim()
                    : "mailto:admin@ftnhs.edu.ph";
            this.pushService = new PushService(vapidPublicKey.trim(), vapidPrivateKey.trim(), subject);
            LOGGER.info("PushNotificationService initialized with RFC 8291 encrypted Web Push.");
        } catch (Exception e) {
            LOGGER.severe("Failed to initialize PushService: " + e.getMessage());
        }
    }

    public void sendNotificationToAll(String payload) {
        String displayTitle = "FTNHS Weather Advisory";
        String displayBody = payload;

        try {
            JsonNode root = objectMapper.readTree(payload);
            if (root.hasNonNull("title")) {
                displayTitle = root.get("title").asText();
            }
            if (root.hasNonNull("body")) {
                displayBody = root.get("body").asText();
            }
        } catch (Exception ignored) {}

        // 1. Save cleaned log to Notification History Log
        try {
            NotificationLog logEntry = new NotificationLog();
            logEntry.setTitle(displayTitle);
            logEntry.setBody(displayBody);
            logEntry.setSentAt(OffsetDateTime.now(ZoneId.of("Asia/Manila")));
            notificationLogRepository.save(logEntry);
            LOGGER.info("Notification saved to history log successfully.");
        } catch (Exception e) {
            LOGGER.warning("Failed to save notification to history log: " + e.getMessage());
        }

        if (pushService == null) {
            LOGGER.warning("PushService not initialized; skipping Web Push dispatch.");
            return;
        }

        // 2. Broadcast RFC 8291 encrypted push to all active subscriptions
        List<PushSubscription> subscriptions = subscriptionRepository.findAll();
        LOGGER.info("Found " + subscriptions.size() + " push subscription(s) to notify.");

        for (PushSubscription sub : subscriptions) {
            try {
                Notification notification = new Notification(
                        sub.getEndpoint(),
                        sub.getP256dh(),
                        sub.getAuth(),
                        payload.getBytes(StandardCharsets.UTF_8)
                );
                HttpResponse response = pushService.send(notification);
                int status = response.getStatusLine().getStatusCode();
                LOGGER.info("Push response (" + status + ") for: " + sub.getEndpoint());

                if (status == 410 || status == 404 || status == 401) {
                    subscriptionRepository.delete(sub);
                }
            } catch (Exception e) {
                LOGGER.warning("Failed to send push notification: " + e.getMessage());
                if (e.getMessage() != null && (e.getMessage().contains("410") || e.getMessage().contains("404") || e.getMessage().contains("Unauthorized"))) {
                    subscriptionRepository.delete(sub);
                }
            }
        }
    }
}
