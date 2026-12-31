package com.example.notifications.worker;

import com.example.notifications.delivery.CaptureSmtpEmailAdapter;
import com.example.notifications.delivery.EmailAdapter;
import com.example.notifications.delivery.EmailDeliveryService;
import com.example.notifications.delivery.EmailPolicyStore;
import com.example.notifications.delivery.JdbcEmailPolicyStore;
import com.example.notifications.delivery.JdbcRecipientDirectory;
import com.example.notifications.delivery.RealtimePublisher;
import com.example.notifications.delivery.RecipientDirectory;
import com.example.notifications.persistence.DeliveryPolicyRepository;
import com.example.notifications.persistence.DeliveryWorkRepository;
import com.example.notifications.persistence.NotificationRepository;
import com.example.notifications.security.ActiveUserDirectory;
import com.example.notifications.service.NotificationConsumer;
import com.example.notifications.taskapi.TaskApiClient;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.RestClient;

/**
 * Delivery wiring: the consumer, repositories, task API client, email path and the worker. The
 * worker runs unless {@code notifications.worker.enabled=false} (tests that drive the task API
 * themselves turn it off).
 */
@Configuration
@Profile("!migrate")
@EnableConfigurationProperties({DeliveryConfiguration.EmailProperties.class, DeliveryConfiguration.RealtimeProperties.class})
public class DeliveryConfiguration {

    /** Local capture SMTP settings; no credentials, no relay. */
    @ConfigurationProperties("email")
    public record EmailProperties(String smtpHost, Integer smtpPort, String sender, URI siteUrl) {
    }

    /** Server-only Broadcast publisher settings; the key never enters frontend config. */
    @ConfigurationProperties("realtime")
    public record RealtimeProperties(URI broadcastUrl, String secretKey) {
        @Override
        public String toString() {
            return "RealtimeProperties[broadcastUrl=" + broadcastUrl + ", secretKey=<redacted>]";
        }
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    NotificationConsumer notificationConsumer(JdbcTemplate jdbc, PlatformTransactionManager transactions,
            ActiveUserDirectory directory, Clock clock) {
        return new NotificationConsumer(jdbc, transactions, directory, clock);
    }

    @Bean
    NotificationRepository notificationRepository(JdbcTemplate jdbc) {
        return new NotificationRepository(jdbc);
    }

    @Bean
    DeliveryWorkRepository deliveryWorkRepository(JdbcTemplate jdbc) {
        return new DeliveryWorkRepository(jdbc);
    }

    @Bean
    DeliveryPolicyRepository deliveryPolicyRepository(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        return new DeliveryPolicyRepository(jdbc, transactions);
    }

    /** Named apart from the {@code taskApiClient} RestClient it wraps. */
    @Bean
    TaskApiClient taskApi(@Qualifier("taskApiClient") RestClient taskApiClient) {
        return new TaskApiClient(taskApiClient);
    }

    @Bean
    EmailPolicyStore emailPolicyStore(JdbcTemplate jdbc) {
        return new JdbcEmailPolicyStore(jdbc);
    }

    @Bean
    RecipientDirectory recipientDirectory(JdbcTemplate jdbc) {
        return new JdbcRecipientDirectory(jdbc);
    }

    @Bean
    EmailAdapter emailAdapter(EmailProperties properties) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(properties.smtpHost());
        sender.setPort(properties.smtpPort() == null ? 1025 : properties.smtpPort());
        Properties mail = new Properties();
        mail.put("mail.smtp.connectiontimeout", "5000");
        mail.put("mail.smtp.timeout", "5000");
        mail.put("mail.smtp.writetimeout", "5000");
        sender.setJavaMailProperties(mail);
        return new CaptureSmtpEmailAdapter(sender, properties.sender());
    }

    @Bean
    EmailDeliveryService emailDeliveryService(EmailAdapter adapter, EmailPolicyStore policy,
            RecipientDirectory directory, TaskApiClient taskApi, EmailProperties properties, Clock clock) {
        return new EmailDeliveryService(adapter, policy, directory, taskApi, properties.siteUrl(), clock);
    }

    @Bean
    EmailChannelHandler emailChannelHandler(EmailDeliveryService email, NotificationRepository notifications) {
        return new EmailChannelHandler(email, notifications);
    }

    @Bean
    RealtimePublisher realtimePublisher(RealtimeProperties properties, ActiveUserDirectory directory,
            TaskApiClient taskApi, Clock clock) {
        return new RealtimePublisher(properties.broadcastUrl(), properties.secretKey(), directory, taskApi,
                RealtimePublisher.defaultHttpClient(), clock);
    }

    @Bean
    RealtimeChannelHandler realtimeChannelHandler(RealtimePublisher publisher, NotificationRepository notifications) {
        return new RealtimeChannelHandler(publisher, notifications);
    }

    @Bean
    @ConditionalOnProperty(name = "notifications.worker.enabled", havingValue = "true", matchIfMissing = true)
    NotificationWorker notificationWorker(TaskApiClient taskApi, NotificationConsumer consumer,
            DeliveryWorkRepository work, List<DeliveryChannelHandler> handlers, Clock clock) {
        String host = System.getenv().getOrDefault("HOSTNAME", "notifications");
        String workerId = (host.length() > 100 ? host.substring(0, 100) : host) + "-" + UUID.randomUUID();
        return new NotificationWorker(taskApi, consumer, work, handlers, clock, workerId);
    }
}
