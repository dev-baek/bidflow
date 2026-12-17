package com.bidflow.runtime;

import java.security.Principal;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestController
@RequestMapping("/api/v1/me")
class MemberAccountController {
    private final MemberAccounts accounts;

    MemberAccountController(MemberAccounts accounts) {
        this.accounts = accounts;
    }

    @GetMapping("/profile")
    ResponseEntity<MemberAccounts.Profile> profile(Principal actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(accounts.profile(actor.getName()));
    }

    @PostMapping("/profile")
    ResponseEntity<MemberAccounts.Profile> register(Principal actor, @RequestBody ProfileInput body) {
        var result = accounts.register(actor.getName(), body.nickname());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .cacheControl(CacheControl.noStore()).body(result.profile());
    }

    @PatchMapping("/profile")
    ResponseEntity<MemberAccounts.Profile> update(Principal actor, @RequestBody ProfileInput body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(accounts.update(actor.getName(), body.nickname(), body.version()));
    }

    @PostMapping("/withdrawal")
    ResponseEntity<?> withdraw(Principal actor) {
        if (!accounts.withdraw(actor.getName())) {
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(Map.of("status", "WITHDRAWING"));
    }

    record ProfileInput(String nickname, Long version) {}
}

@RestControllerAdvice
class MemberAccountErrors {
    @ExceptionHandler(MemberAccounts.Failure.class)
    ResponseEntity<Map<String, String>> memberError(MemberAccounts.Failure failure) {
        return ResponseEntity.status(failure.status).cacheControl(CacheControl.noStore())
                .body(Map.of("code", failure.getMessage()));
    }
}
