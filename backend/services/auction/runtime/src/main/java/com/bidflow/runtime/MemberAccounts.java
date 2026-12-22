package com.bidflow.runtime;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class MemberAccounts {
    private static final Logger log = LoggerFactory.getLogger(MemberAccounts.class);
    private static final String PROFILE_SELECT = """
            select nickname, status, version, created_at, updated_at from member_account where subject = ?
            """;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final boolean enforce;
    private final boolean split;
    private final boolean splitWithdrawalEnabled;
    private final ObjectProvider<MemberIdentityDisabler> disabler;
    private final ObjectProvider<CatalogRegistrationRoute> catalog;

    MemberAccounts(JdbcTemplate db, TransactionTemplate tx, Clock clock,
            @Value("${bidflow.members.require-profile:false}") boolean enforce,
            @Value("${bidflow.members.split-withdrawal-enabled:false}") boolean splitWithdrawalEnabled,
            Environment environment, ObjectProvider<MemberIdentityDisabler> disabler,
            ObjectProvider<CatalogRegistrationRoute> catalog) {
        this.db = db;
        this.tx = tx;
        this.clock = clock;
        this.enforce = enforce;
        this.split = environment.matchesProfiles("catalog-creation", "catalog-cutover", "catalog-aws", "catalog-aws-events");
        this.splitWithdrawalEnabled = splitWithdrawalEnabled;
        this.disabler = disabler;
        this.catalog = catalog;
    }

    Profile profile(String subject) {
        return active(find(subject, "")).orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND"));
    }

    Registration register(String subject, String nickname) {
        String name = validNickname(nickname);
        return tx.execute(status -> {
            var now = time();
            int inserted = db.update("""
                    insert into member_account (subject, nickname, created_at, updated_at)
                    values (?, ?, ?, ?) on conflict (subject) do nothing
                    """, subject, name, now, now);
            Profile profile = active(find(subject, " for update")).orElseThrow();
            if (!profile.nickname().equals(name)) throw failure(HttpStatus.CONFLICT, "PROFILE_ALREADY_EXISTS");
            return new Registration(inserted == 1, profile);
        });
    }

    Profile update(String subject, String nickname, Long version) {
        String name = validNickname(nickname);
        if (version == null || version < 1) throw failure(HttpStatus.BAD_REQUEST, "INVALID_PROFILE_VERSION");
        return tx.execute(status -> {
            Profile current = active(find(subject, " for update"))
                    .orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND"));
            if (current.version() != version) throw failure(HttpStatus.CONFLICT, "PROFILE_VERSION_MISMATCH");
            db.update("update member_account set nickname = ?, version = version + 1, updated_at = ? where subject = ?",
                    name, time(), subject);
            return find(subject, "").orElseThrow();
        });
    }

    // Lock the member in the same transaction as the monolith's durable trade write.
    <T> T trade(String subject, Supplier<T> action) {
        return tx.execute(status -> {
            requireTradingMember(subject, " for update");
            return action.get();
        });
    }

    void checkTrade(String subject) {
        requireTradingMember(subject, "");
    }

    private void requireTradingMember(String subject, String lock) {
        if (active(find(subject, lock)).isEmpty() && enforce) {
            throw failure(HttpStatus.FORBIDDEN, "PROFILE_REQUIRED");
        }
    }

    boolean withdraw(String subject) {
        if (!withdrawalsEnabled()) throw failure(HttpStatus.SERVICE_UNAVAILABLE, "WITHDRAWAL_UNAVAILABLE");
        Long version = tx.execute(status -> {
            Profile current = find(subject, " for update")
                    .orElseThrow(() -> failure(HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND"));
            if ("WITHDRAWN".equals(current.status())) return null;
            if ("WITHDRAWING".equals(current.status())) return current.version();
            if (hasOpenObligations(subject)) throw failure(HttpStatus.CONFLICT, "ACTIVE_AUCTION_OBLIGATIONS");
            var now = time();
            db.update("""
                    update member_account set status = 'WITHDRAWING', withdrawal_next_attempt_at = ?,
                        version = version + 1, updated_at = ? where subject = ?
                    """, now, now, subject);
            return current.version() + 1;
        });
        if (version == null) return false;
        if (split) {
            // Persist the withdrawal intent before calling Catalog. A timeout can follow a remote commit.
            var result = tx.execute(status -> {
                var current = find(subject, " for update").orElseThrow();
                if (current.version() != version) {
                    return "ACTIVE".equals(current.status()) ? Fence.BLOCKED : Fence.READY;
                }
                return releasePending(subject) ? Fence.RELEASE : confirmCatalogFence(subject, version);
            });
            if (result == Fence.BLOCKED || (result == Fence.RELEASE && releaseCatalogFence(subject, version))) {
                throw failure(HttpStatus.CONFLICT, "ACTIVE_AUCTION_OBLIGATIONS");
            }
        }
        return true;
    }

    private boolean hasOpenObligations(String subject) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from auction where seller_id = ? and status in ('SCHEDULED', 'ACTIVE'))
                    or exists(select 1 from bid_request where bidder_id = ? and status = 'RECEIVED')
                    or exists(select 1 from bid_ledger b join auction a using (auction_id)
                        where b.bidder_id = ? and b.decision = 'ACCEPTED' and a.status in ('SCHEDULED', 'ACTIVE'))
                """, Boolean.class, subject, subject, subject));
    }

    boolean withdrawalsEnabled() {
        return enforce && disabler.getIfAvailable() != null
                && (!split || (splitWithdrawalEnabled && catalog.getIfAvailable() != null));
    }

    @Scheduled(fixedDelayString = "${bidflow.members.withdrawal-poll-ms:5000}", scheduler = "memberWithdrawalScheduler")
    void processWithdrawal() {
        if (!withdrawalsEnabled()) return;
        var release = tx.execute(status -> {
            var next = db.query("""
                select subject, version, withdrawal_release_pending from member_account
                where status = 'WITHDRAWING' and withdrawal_next_attempt_at <= ?
                order by withdrawal_next_attempt_at limit 1 for update skip locked
                """, rows -> rows.next() ? new Withdrawal(rows.getString(1), rows.getLong(2), rows.getBoolean(3)) : null, time());
            if (next == null) return null;
            if (next.releasePending()) return split ? next : null;
            var fence = split ? confirmCatalogFence(next.subject(), next.version()) : Fence.READY;
            if (fence == Fence.RELEASE) return next;
            if (fence == Fence.READY) {
                finishWithdrawal(next.subject());
            }
            return null;
        });
        if (release != null) releaseCatalogFence(release.subject(), release.version());
    }

    private Fence confirmCatalogFence(String subject, long version) {
        var route = catalog.getObject();
        final boolean frozen;
        try {
            frozen = route.freezeMember(subject, version);
        } catch (RuntimeException failure) {
            return retryCatalogFence(subject);
        }
        if (frozen) {
            // Catalog first commits the registration result only after Auction has committed its decision.
            // Once frozen, registrations that arrive late cannot introduce another auction.
            if (!hasOpenObligations(subject)) return Fence.READY;
            // Commit the release intent before sending thaw. A delayed thaw must never follow a disable decision
            // for the same withdrawal, even if the obligation disappears while the response is in flight.
            db.update("update member_account set withdrawal_release_pending = true where subject = ?", subject);
            return Fence.RELEASE;
        }
        reactivate(subject);
        return Fence.BLOCKED;
    }

    private boolean releaseCatalogFence(String subject, long version) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            var current = find(subject, " for update").orElseThrow();
            if (current.version() != version) return "ACTIVE".equals(current.status());
            if (!releasePending(subject)) return false;
            try {
                catalog.getObject().thawMember(subject, version);
            } catch (RuntimeException failure) {
                retryCatalogFence(subject);
                return false;
            }
            reactivate(subject);
            return true;
        }));
    }

    private boolean releasePending(String subject) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select withdrawal_release_pending from member_account where subject = ?
                """, Boolean.class, subject));
    }

    private void reactivate(String subject) {
        db.update("""
                update member_account set status = 'ACTIVE', withdrawal_next_attempt_at = null,
                    withdrawal_release_pending = false, version = version + 1, updated_at = ? where subject = ?
                """, time(), subject);
    }

    private Fence retryCatalogFence(String subject) {
        log.warn("Catalog withdrawal gate not confirmed; retry scheduled");
        deferWithdrawal(subject);
        return Fence.RETRY;
    }

    private void deferWithdrawal(String subject) {
        db.update("update member_account set withdrawal_next_attempt_at = ? where subject = ?", time().plusMinutes(1), subject);
    }

    private void finishWithdrawal(String subject) {
        try {
            disabler.getObject().disable(subject);
        } catch (RuntimeException failure) {
            log.warn(
                    "Account identity disable failed; retry scheduled ({})", failure.getClass().getSimpleName());
            deferWithdrawal(subject);
            return;
        }
        var now = time();
        db.update("""
                update member_account set status = 'WITHDRAWN', nickname = null, withdrawn_at = ?,
                    withdrawal_next_attempt_at = null, updated_at = ?, version = version + 1 where subject = ?
                """, now, now, subject);
    }

    private Optional<Profile> find(String subject, String lock) {
        return db.query(PROFILE_SELECT + lock, rows -> rows.next() ? Optional.of(new Profile(
                rows.getString("nickname"), rows.getString("status"), rows.getLong("version"),
                rows.getObject("created_at", OffsetDateTime.class).toInstant(),
                rows.getObject("updated_at", OffsetDateTime.class).toInstant())) : Optional.empty(), subject);
    }

    private Optional<Profile> active(Optional<Profile> profile) {
        if (profile.isPresent() && !"ACTIVE".equals(profile.get().status())) {
            throw failure(HttpStatus.FORBIDDEN, "ACCOUNT_INACTIVE");
        }
        return profile;
    }

    private OffsetDateTime time() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String validNickname(String value) {
        String name = value == null ? "" : value.strip();
        int length = name.codePointCount(0, name.length());
        if (length < 2 || length > 30 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw failure(HttpStatus.BAD_REQUEST, "INVALID_NICKNAME");
        }
        return name;
    }

    private static Failure failure(HttpStatus status, String code) {
        return new Failure(status, code);
    }

    record Profile(String nickname, String status, long version, Instant createdAt, Instant updatedAt) {}
    record Registration(boolean created, Profile profile) {}
    private record Withdrawal(String subject, long version, boolean releasePending) {}
    private enum Fence { READY, BLOCKED, RETRY, RELEASE }

    static final class Failure extends RuntimeException {
        final HttpStatus status;
        Failure(HttpStatus status, String code) {
            super(code);
            this.status = status;
        }
    }
}
