package com.taca.inventory.outbox;

import com.taca.inventory.observability.metrics.InventoryMetrics;
import com.taca.inventory.observability.trace.KafkaTracePropagator;
import com.taca.inventory.observability.trace.TraceContext;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int MAX_ERROR_LENGTH = 1000;
    private static final String HEADER_EVENT_TYPE = "event_type";
    private static final String HEADER_DLQ_REASON = "dlq_reason";

    @FunctionalInterface
    public interface BackoffSleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final KafkaTracePropagator tracePropagator;
    private final OutboxProperties properties;
    private final InventoryMetrics inventoryMetrics;
    private final Clock clock;
    private final BackoffSleeper sleeper;

    @Autowired
    public OutboxPublisher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            KafkaTracePropagator tracePropagator,
            OutboxProperties properties,
            InventoryMetrics inventoryMetrics
    ) {
        this(
                outboxRepository,
                kafkaTemplate,
                tracePropagator,
                properties,
                inventoryMetrics,
                Clock.systemUTC(),
                Thread::sleep
        );
    }

    public OutboxPublisher(
            OutboxRepository outboxRepository,
            KafkaTemplate<String, String> kafkaTemplate,
            KafkaTracePropagator tracePropagator,
            OutboxProperties properties,
            InventoryMetrics inventoryMetrics,
            Clock clock,
            BackoffSleeper sleeper
    ) {
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository must not be null");
        this.kafkaTemplate = Objects.requireNonNull(kafkaTemplate, "kafkaTemplate must not be null");
        this.tracePropagator = Objects.requireNonNull(tracePropagator, "tracePropagator must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.inventoryMetrics = Objects.requireNonNull(inventoryMetrics, "inventoryMetrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper must not be null");
    }

    @Scheduled(fixedDelayString = "${inventory.outbox.poll-interval-ms:1000}")
    public int publishScheduledBatch() {
        return publishPendingBatch();
    }

    public int publishPendingBatch() {
        List<OutboxEventRow> pending = outboxRepository.findPendingBatch(properties.batchSize());
        int publishedCount = 0;
        for (OutboxEventRow row : pending) {
            if (publishSingle(row)) {
                publishedCount++;
            }
        }
        return publishedCount;
    }

    boolean publishSingle(OutboxEventRow row) {
        long startNanos = System.nanoTime();
        int currentAttempt = row.attemptCount();
        String lastError = null;
        String outcome = "error";

        while (currentAttempt < properties.maxAttempts()) {
            currentAttempt++;
            try {
                ProducerRecord<String, String> record = buildRecord(targetTopic(row), row, null);
                kafkaTemplate.send(record).get(properties.sendTimeoutMs(), TimeUnit.MILLISECONDS);
                outboxRepository.markPublished(row.id(), currentAttempt, nowMicros());
                outcome = "published";
                recordDuration(outcome, startNanos);
                return true;
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                lastError = truncateError(ex);
                boolean exhausted = currentAttempt >= properties.maxAttempts();
                Instant dlqAt = exhausted ? nowMicros() : null;
                outboxRepository.recordAttemptFailure(row.id(), currentAttempt, lastError, dlqAt);

                if (exhausted) {
                    outcome = "dlq";
                    sendToDlqBestEffort(row, lastError);
                    recordDuration(outcome, startNanos);
                    return false;
                }

                if (properties.backoffMs() > 0L) {
                    try {
                        sleeper.sleep(properties.backoffMs());
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        recordDuration(outcome, startNanos);
        return false;
    }

    private void sendToDlqBestEffort(OutboxEventRow row, String reason) {
        try {
            ProducerRecord<String, String> dlqRecord = buildRecord(properties.dlqTopic(), row, reason);
            kafkaTemplate.send(dlqRecord).get(properties.sendTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Failed best-effort DLQ publish for outbox_id={} error={}",
                    row.id(), ex.getClass().getSimpleName());
        }
    }

    private ProducerRecord<String, String> buildRecord(String topic, OutboxEventRow row, String dlqReason) {
        ProducerRecord<String, String> record = new ProducerRecord<>(
                topic,
                row.aggregateId().toString(),
                row.payload()
        );
        record.headers().add(HEADER_EVENT_TYPE, row.eventType().getBytes(StandardCharsets.UTF_8));
        record.headers().add("event_id", row.id().toString().getBytes(StandardCharsets.UTF_8));
        if (dlqReason != null) {
            record.headers().add(HEADER_DLQ_REASON, dlqReason.getBytes(StandardCharsets.UTF_8));
        }
        TraceContext traceContext = TraceContext.parseOrCreate(row.traceparent(), row.tracestate(), row.requestId());
        tracePropagator.inject(record.headers(), traceContext);
        return record;
    }

    private String targetTopic(OutboxEventRow row) {
        return (row.topic() == null || row.topic().isBlank()) ? properties.topic() : row.topic();
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private void recordDuration(String outcome, long startNanos) {
        inventoryMetrics.recordOperationDuration(
                "outbox_publish",
                outcome,
                outcome,
                Duration.ofNanos(System.nanoTime() - startNanos)
        );
    }

    static String truncateError(Throwable ex) {
        String msg = ex.getClass().getSimpleName()
                + (ex.getMessage() != null ? ": " + ex.getMessage() : "");
        return msg.length() <= MAX_ERROR_LENGTH ? msg : msg.substring(0, MAX_ERROR_LENGTH);
    }
}
