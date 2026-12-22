package com.bidflow.adapters.persistence;

import com.bidflow.application.auction.AuctionCreationDecider;
import com.bidflow.domain.listing.Auction;
import com.bidflow.event.AuctionCreationEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcAuctionCreationStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Clock clock;
    private final Supplier<UUID> ids;

    public JdbcAuctionCreationStore(DataSource dataSource, ObjectMapper json, Clock clock, Supplier<UUID> ids) {
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
        this.clock = clock;
        this.ids = ids;
    }

    public Receipt persist(AuctionCreationDecider.Request request, String correlationId) {
        String requestJson = requestData(request);
        return transaction.execute(tx -> {
            var prior = find(request.registrationId(), requestJson);
            if (prior.isPresent()) return prior.get();

            var now = clock.instant();
            var decided = AuctionCreationDecider.decide(request, now, Optional.empty());
            var reason = decided instanceof AuctionCreationDecider.Rejected rejected ? rejected.reason() : null;
            var resultId = ids.get();
            var draft = request.draft();
            Timestamp when = Timestamp.from(now);
            int claimed = jdbc.update("""
                    insert into auction_creation_decision
                        (registration_id,product_id,auction_id,request_data,reason_code,result_event_id,decided_at)
                        values (?,?,?,cast(? as jsonb),?,?,?) on conflict do nothing
                    """, request.registrationId(), draft.productId(), draft.auctionId(), requestJson,
                    reason == null ? null : reason.name(), resultId, when);
            // If another transaction won, this fresh statement sees its committed result.
            if (claimed == 0) return find(request.registrationId(), requestJson).orElseThrow(JdbcAuctionCreationStore::conflict);

            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists (select 1 from product where product_id=?) or exists (select 1 from auction where auction_id=?)
                    """, Boolean.class, draft.productId(), draft.auctionId()))) throw conflict();

            if (decided instanceof AuctionCreationDecider.Created created) {
                insertAuction(request, created.auction(), when);
                JdbcSearchStateOutbox.append(jdbc, draft.auctionId(), ids.get(), correlationId, now);
            }

            var resultPayload = new HashMap<String, Object>(Map.of("registrationId", request.registrationId(),
                    "productId", draft.productId(), "auctionId", draft.auctionId()));
            if (reason != null) resultPayload.put("reasonCode", reason.name());
            jdbc.update("""
                    insert into outbox_event (event_id,aggregate_type,aggregate_id,topic,partition_key,
                        correlation_id,event_type,schema_version,payload,occurred_at)
                    values (?,'AuctionCreation',?,?,?,?,?,1,cast(? as jsonb),?)
                    """, resultId, request.registrationId(), AuctionCreationEvent.RESULT_TOPIC, draft.productId().toString(),
                    correlationId, reason == null ? AuctionCreationEvent.CREATED : AuctionCreationEvent.REJECTED,
                    json(resultPayload), when);
            return new Receipt(resultId, reason);
        });
    }

    private Optional<Receipt> find(UUID id, String requestJson) {
        return jdbc.query("""
                select request_data=cast(? as jsonb) as same_request, result_event_id, reason_code
                from auction_creation_decision where registration_id=?
                """, result -> {
            if (!result.next()) return Optional.empty();
            if (!result.getBoolean("same_request")) throw conflict();
            String reason = result.getString("reason_code");
            return Optional.of(new Receipt(result.getObject("result_event_id", UUID.class),
                    reason == null ? null : AuctionCreationDecider.Reason.valueOf(reason)));
        }, requestJson, id);
    }

    private void insertAuction(AuctionCreationDecider.Request request, Auction auction, Timestamp when) {
        jdbc.update("""
                insert into product (product_id,seller_id,title,category_id,status,catalog_has_thumbnail,created_at,updated_at)
                values (?,?,?,?,'PUBLISHED',?,?,?)
                """, auction.productId(), auction.sellerId(), request.title(), request.categoryId(), request.hasThumbnail(), when, when);
        jdbc.update("""
                insert into auction (auction_id,product_id,seller_id,status,starting_price,current_price,starts_at,ends_at,version,created_at,updated_at)
                values (?,?,?,?,?,?,?,?,?,?,?)
                """, auction.auctionId(), auction.productId(), auction.sellerId(), auction.status().name(), auction.startingPrice(),
                auction.currentPrice(), Timestamp.from(auction.startsAt()), Timestamp.from(auction.endsAt()), auction.version(), when, when);
    }

    private String requestData(AuctionCreationDecider.Request request) {
        var draft = request.draft();
        return json(Map.of("productId", draft.productId(), "auctionId", draft.auctionId(), "sellerId", draft.sellerId(),
                "title", request.title(), "categoryId", request.categoryId(), "hasThumbnail", request.hasThumbnail(),
                "startingPrice", draft.startingPrice(), "startsAt", draft.startsAt().toString(), "endsAt", draft.endsAt().toString(),
                "acceptedAt", request.acceptedAt().toString()));
    }

    private String json(Map<String, Object> fields) {
        try { return json.writeValueAsString(fields); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("auction creation serialization failed", failure); }
    }

    private static IllegalArgumentException conflict() { return new IllegalArgumentException("conflicting auction creation request"); }

    public record Receipt(UUID resultEventId, AuctionCreationDecider.Reason reason) { }
}
