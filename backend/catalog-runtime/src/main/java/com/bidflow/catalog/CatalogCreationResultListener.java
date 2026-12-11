package com.bidflow.catalog;

import com.bidflow.adapters.events.AuctionCreationMessageReader;
import com.bidflow.event.AuctionCreationEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@Profile({"local-catalog & catalog-creation & !verification & !msk", "verification & catalog-aws & catalog-aws-events & msk"})
class CatalogCreationResultListener {
    private final JdbcCatalogReceiptStore store;
    private final AuctionCreationMessageReader reader;

    CatalogCreationResultListener(JdbcCatalogReceiptStore store, ObjectMapper mapper) {
        this.store = store;
        reader = new AuctionCreationMessageReader(mapper);
    }

    @KafkaListener(topics = AuctionCreationEvent.RESULT_TOPIC, groupId = "catalog-auction-result",
            properties = {"auto.offset.reset=earliest", "allow.auto.create.topics=false", "enable.auto.commit=false"})
    void consume(ConsumerRecord<String, String> record) {
        var envelope = reader.read(record.value(), Instant.now());
        store.applyResult(AuctionCreationEvent.readResult(record.key(), envelope));
    }

    @Bean static CommonErrorHandler catalogResultErrorHandler(KafkaTemplate<Object, Object> kafka) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka, (record, failure) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        var errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000, 2));
        // A valid creation result must not be skipped while its destination DB is temporarily unavailable.
        errorHandler.setBackOffFunction((record, failure) ->
                failure instanceof TransientDataAccessException || failure instanceof DataAccessResourceFailureException
                        || failure instanceof CannotCreateTransactionException
                        ? new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS) : null);
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        return errorHandler;
    }
}
