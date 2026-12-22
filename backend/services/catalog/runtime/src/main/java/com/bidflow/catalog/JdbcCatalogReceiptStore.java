package com.bidflow.catalog;

import static java.util.Map.entry;

import com.bidflow.application.listing.IdentifierGenerator;
import com.bidflow.domain.listing.AuctionDraft;
import com.bidflow.domain.listing.ProductDraft;
import com.bidflow.event.AuctionCreationEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

final class JdbcCatalogReceiptStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;

    JdbcCatalogReceiptStore(DataSource source, ObjectMapper json) {
        jdbc = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.json = json;
    }

    Optional<StoredReceipt> find(String seller, String key) {
        return jdbc.query("""
                select registration_id, product_id, state, auction_id, reason_code, payload_hash, hash_version
                from catalog_registration where seller_id=? and idempotency_key=?
                """, row -> {
            if (!row.next()) return Optional.empty();
            var state = CatalogReceipt.State.valueOf(row.getString("state"));
            return Optional.of(new StoredReceipt(new CatalogReceipt(row.getObject("registration_id", UUID.class),
                    row.getObject("product_id", UUID.class), state,
                    state == CatalogReceipt.State.CREATED ? row.getObject("auction_id", UUID.class) : null,
                    row.getString("reason_code")), row.getString("payload_hash"), row.getInt("hash_version")));
        }, seller, key);
    }

    StoredReceipt accept(String key, String hash, UUID registrationId, ProductDraft product,
                         AuctionDraft draft, Instant acceptedAt, IdentifierGenerator ids, String thumbnail) {
        return transaction.execute(status -> {
            var gate = lockMemberRegistration(draft.sellerId());
            var previous = find(draft.sellerId(), key);
            if (previous.isPresent()) return previous.get();
            if (gate.frozen()) throw new RegistrationFrozen();

            Timestamp when = Timestamp.from(acceptedAt);
            UUID productId = draft.productId();
            int claimed = jdbc.update("""
                    insert into catalog_registration (seller_id,idempotency_key,payload_hash,registration_id,product_id,auction_id,state,accepted_at,hash_version)
                    values (?,?,?,?,?,?,'PENDING',?,2) on conflict (seller_id,idempotency_key) do nothing
                    """, draft.sellerId(), key, hash, registrationId, productId, draft.auctionId(), when);
            // A fresh READ COMMITTED statement sees the conflicting transaction after INSERT waits for its commit.
            if (claimed == 0) return find(draft.sellerId(), key).orElseThrow();

            jdbc.update("""
                    insert into catalog_product (product_id,seller_id,title,description,category_id,condition_grade,status,created_at)
                    values (?,?,?,?,?,?,'UNPUBLISHED',?)
                    """, productId, draft.sellerId(), product.title(), product.description(), product.categoryId(),
                    product.conditionGrade().name(), when);
            for (int i = 0; i < product.imageObjectKeys().size(); i++) {
                jdbc.update("""
                        insert into catalog_product_image (image_id,product_id,object_key,display_order,thumbnail_object_key)
                        values (?,?,?,?,?)
                        """, ids.nextUuid(), productId, product.imageObjectKeys().get(i), i, i == 0 ? thumbnail : null);
            }
            jdbc.update("""
                    insert into catalog_creation_outbox (event_id,registration_id,topic,partition_key,event_type,schema_version,correlation_id,payload,occurred_at)
                    values (?,?,?,?,?,1,?,cast(? as jsonb),?)
                    """, ids.nextUuid(), registrationId, AuctionCreationEvent.COMMAND_TOPIC, productId.toString(),
                    AuctionCreationEvent.REQUESTED, registrationId.toString(), payload(registrationId, product, draft, acceptedAt), when);
            return new StoredReceipt(new CatalogReceipt(registrationId, productId, CatalogReceipt.State.PENDING, null, null), hash, 2);
        });
    }

    boolean freezeMemberRegistration(String seller, long version) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            var gate = lockMemberRegistration(seller);
            if (gate.version() == version) return gate.frozen();
            if (gate.frozen() || gate.version() > version) throw new WithdrawalVersionConflict();
            boolean pending = Boolean.TRUE.equals(jdbc.queryForObject("""
                    select exists (select 1 from catalog_registration where seller_id=? and state='PENDING')
                    """, Boolean.class, seller));
            updateGate(seller, version, !pending);
            return !pending;
        }));
    }

    void thawMemberRegistration(String seller, long version) {
        transaction.executeWithoutResult(status -> {
            var gate = lockMemberRegistration(seller);
            if (gate.version() != version) throw new WithdrawalVersionConflict();
            if (gate.frozen()) updateGate(seller, version, false);
        });
    }

    private MemberRegistrationGate lockMemberRegistration(String seller) {
        jdbc.update("""
                insert into catalog_member_registration_gate (seller_id) values (?) on conflict do nothing
                """, seller);
        return jdbc.queryForObject("""
                select withdrawal_version, frozen from catalog_member_registration_gate where seller_id=? for update
                """, (row, index) -> new MemberRegistrationGate(row.getLong(1), row.getBoolean(2)), seller);
    }

    private void updateGate(String seller, long version, boolean frozen) {
        jdbc.update("""
                update catalog_member_registration_gate set withdrawal_version=?, frozen=? where seller_id=?
                """, version, frozen, seller);
    }

    void applyResult(AuctionCreationEvent.Result result) {
        transaction.executeWithoutResult(tx -> {
            var prior = jdbc.query("""
                    select state, reason_code from catalog_registration
                    where registration_id=? and product_id=? and auction_id=? for update
                    """, row -> row.next() ? new FinalState(row.getString("state"), row.getString("reason_code")) : null,
                    result.registrationId(), result.productId(), result.auctionId());
            if (prior == null) throw new IllegalArgumentException("auction result does not match a Catalog receipt");
            boolean created = result.reasonCode() == null;
            var terminal = new FinalState(created ? "CREATED" : "REJECTED", result.reasonCode());
            if (prior.equals(terminal)) return;
            if (!prior.state().equals("PENDING")) throw new IllegalArgumentException("conflicting terminal auction result");

            if (created && jdbc.update("update catalog_product set status='PUBLISHED' where product_id=? and status='UNPUBLISHED'",
                    result.productId()) != 1) throw new IllegalStateException("Catalog product cannot be published");
            jdbc.update("update catalog_registration set state=?, reason_code=? where registration_id=?",
                    terminal.state(), terminal.reason(), result.registrationId());
        });
    }

    private String payload(UUID id, ProductDraft product, AuctionDraft draft, Instant acceptedAt) {
        try {
            return json.writeValueAsString(Map.ofEntries(entry("registrationId", id), entry("productId", draft.productId()),
                    entry("auctionId", draft.auctionId()), entry("sellerId", draft.sellerId()), entry("title", product.title()),
                    entry("categoryId", product.categoryId()), entry("hasThumbnail", !product.imageObjectKeys().isEmpty()),
                    entry("startingPrice", draft.startingPrice()), entry("startsAt", draft.startsAt().toString()),
                    entry("endsAt", draft.endsAt().toString()), entry("acceptedAt", acceptedAt.toString())));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("catalog command serialization failed", e);
        }
    }

    record StoredReceipt(CatalogReceipt receipt, String hash, int hashVersion) { }
    static final class RegistrationFrozen extends RuntimeException {}
    static final class WithdrawalVersionConflict extends RuntimeException {}
    private record MemberRegistrationGate(long version, boolean frozen) {}
    private record FinalState(String state, String reason) { }
}
