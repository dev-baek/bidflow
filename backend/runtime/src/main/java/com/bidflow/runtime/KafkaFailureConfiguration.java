package com.bidflow.runtime;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ErrorHandlingUtils;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

@Configuration
class KafkaFailureConfiguration {
    private static final Logger log = LoggerFactory.getLogger(KafkaFailureConfiguration.class);
    private final Clock clock;

    KafkaFailureConfiguration(Clock clock) {
        this.clock = clock;
    }

    @Bean
    CommonErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> kafkaTemplate, KafkaListenerEndpointRegistry listeners) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
        recoverer.setHeadersFunction(this::failureHeaders);

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(3);
        backOff.setInitialInterval(1_000L);
        backOff.setMultiplier(2.0d);
        backOff.setMaxInterval(4_000L);

        ConsumerAwareRecordRecoverer preserveUncommittedBid = (record, consumer, exception) -> {
            if (ErrorHandlingUtils.findRootCause(exception) instanceof DirectBidCommandKafkaListener.SettlementFailure failure) {
                log.error("Stopping bid settlement at uncommitted record topic={} partition={} offset={} causeType={}",
                        record.topic(), record.partition(), record.offset(), failure.getCause().getClass().getSimpleName());
                var listener = listeners.getListenerContainer(DirectBidCommandKafkaListener.LISTENER_ID);
                if (listener != null) listener.stopAbnormally(() -> {});
                // A failed recovery must leave this record at its original offset.
                throw failure;
            }
            recoverer.accept(record, consumer, exception);
        };
        DefaultErrorHandler handler = new DefaultErrorHandler(preserveUncommittedBid, backOff);
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        handler.addRetryableExceptions(DirectBidCommandKafkaListener.SettlementFailure.class);
        return handler;
    }

    Headers failureHeaders(ConsumerRecord<?, ?> record, Exception exception) {
        RecordHeaders headers = new RecordHeaders();
        add(headers, "x-original-topic", record.topic());
        add(headers, "x-original-partition", String.valueOf(record.partition()));
        add(headers, "x-original-offset", String.valueOf(record.offset()));
        add(headers, "x-failure-class", KafkaFailureCategory.from(exception).name());
        add(headers, "x-exception-type", exception.getClass().getName());
        add(headers, "x-exception-message", String.valueOf(exception.getMessage()));
        add(headers, "x-failed-at", Instant.now(clock).toString());
        return headers;
    }

    private static void add(Headers headers, String name, String value) {
        headers.add(name, value.getBytes(StandardCharsets.UTF_8));
    }
}
