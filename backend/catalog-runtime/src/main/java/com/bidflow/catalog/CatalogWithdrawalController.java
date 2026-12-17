package com.bidflow.catalog;

import com.bidflow.application.listing.CatalogWithdrawalContract;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"catalog-cutover", "catalog-aws"})
class CatalogWithdrawalController {
    private static final Pattern SUBJECT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._@-]{0,127}");
    private final CatalogCutoverGuard guard;
    private final JdbcCatalogReceiptStore store;

    CatalogWithdrawalController(CatalogCutoverGuard guard, JdbcCatalogReceiptStore store) {
        this.guard = guard;
        this.store = store;
    }

    @PostMapping(CatalogWithdrawalContract.FREEZE)
    ResponseEntity<Void> freeze(HttpServletRequest request) {
        var member = member(request);
        return reply(store.freezeMemberRegistration(member.subject(), member.version())
                ? HttpStatus.NO_CONTENT : HttpStatus.CONFLICT);
    }

    @PostMapping(CatalogWithdrawalContract.THAW)
    ResponseEntity<Void> thaw(HttpServletRequest request) {
        var member = member(request);
        store.thawMemberRegistration(member.subject(), member.version());
        return reply(HttpStatus.NO_CONTENT);
    }

    @ExceptionHandler(JdbcCatalogReceiptStore.WithdrawalVersionConflict.class)
    ResponseEntity<Void> staleVersion() {
        return reply(HttpStatus.PRECONDITION_FAILED);
    }

    private Member member(HttpServletRequest request) {
        if (!guard.authenticated(request)) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var actors = Collections.list(request.getHeaders("X-Actor-Id"));
        var versions = Collections.list(request.getHeaders(CatalogWithdrawalContract.VERSION));
        if (actors.size() != 1 || !SUBJECT.matcher(actors.getFirst()).matches() || versions.size() != 1
                || request.getQueryString() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        try {
            long version = Long.parseLong(versions.getFirst());
            if (version < 1) throw new NumberFormatException();
            return new Member(actors.getFirst(), version);
        } catch (NumberFormatException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private static ResponseEntity<Void> reply(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    private record Member(String subject, long version) {}
}
