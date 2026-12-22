package com.bidflow.runtime;

import com.bidflow.adapters.events.AuctionCreationMessageReader;
import com.bidflow.adapters.persistence.JdbcAuctionCreationStore;
import com.bidflow.application.auction.AuctionCreationDecider;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.event.AuctionCreationEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.kafka.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@Profile({"local & catalog-creation & !verification & !msk", "verification & catalog-aws & catalog-aws-events & msk"})
class CatalogCreationKafkaListener {
    private final Clock clock;
    private final AuctionCreationMessageReader reader;
    private final JdbcAuctionCreationStore store;

    CatalogCreationKafkaListener(DataSource db, Clock clock, ObjectMapper mapper) {
        this.clock = clock;
        reader = new AuctionCreationMessageReader(mapper);
        store = new JdbcAuctionCreationStore(db, mapper, clock, UUID::randomUUID);
    }

    @KafkaListener(topics = AuctionCreationEvent.COMMAND_TOPIC, groupId = "auction-catalog-creation",
            containerFactory = "catalogCreationKafkaListenerFactory", properties = {"auto.offset.reset=earliest", "allow.auto.create.topics=false"})
    void consume(ConsumerRecord<String, String> record) {
        var envelope = reader.read(record.value(), clock.instant());
        var request = AuctionCreationEvent.readRequest(record.key(), envelope);
        var draft = new AuctionDraft(request.auctionId(), request.productId(), request.sellerId(), request.startingPrice(), request.startsAt(), request.endsAt());
        store.persist(new AuctionCreationDecider.Request(request.registrationId(), draft, request.title(), request.categoryId(),
                request.hasThumbnail(), request.acceptedAt()), envelope.correlationId());
    }

    @Bean static ConcurrentKafkaListenerContainerFactory<Object, Object> catalogCreationKafkaListenerFactory(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer, ConsumerFactory<Object, Object> consumer,
            KafkaTemplate<Object, Object> kafka) {
        var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
        configurer.configure(factory, consumer);
        var recoverer = new DeadLetterPublishingRecoverer(kafka, (record, failure) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        var errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000, 2));
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }
}
