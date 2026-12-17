package com.bidflow.runtime;

import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cognitoidentityprovider.CognitoIdentityProviderClient;
import software.amazon.awssdk.services.cognitoidentityprovider.model.UserNotFoundException;

@FunctionalInterface
interface MemberIdentityDisabler {
    void disable(String subject);
}

@Configuration
class MemberIdentityConfiguration {
    private static final Pattern ISSUER = Pattern.compile(
            "https://cognito-idp\\.([a-z0-9-]+)\\.amazonaws\\.com/(\\1_[A-Za-z0-9]+)");

    @Bean
    ThreadPoolTaskScheduler memberWithdrawalScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("member-withdrawal-");
        return scheduler;
    }

    @Bean
    @Profile("local")
    MemberIdentityDisabler localIdentityDisabler() {
        return subject -> { };
    }

    @Bean
    @Profile("!local")
    @ConditionalOnProperty(name = "bidflow.members.cognito-withdrawal-enabled", havingValue = "true")
    CognitoIdentityProviderClient memberCognitoClient(@Value("${bidflow.cognito.issuer-uri}") String issuer) {
        var match = pool(issuer);
        return CognitoIdentityProviderClient.builder().region(Region.of(match.region()))
                .overrideConfiguration(conf -> conf.apiCallTimeout(Duration.ofSeconds(5))
                        .apiCallAttemptTimeout(Duration.ofSeconds(2)))
                .build();
    }

    @Bean
    @Profile("!local")
    @ConditionalOnProperty(name = "bidflow.members.cognito-withdrawal-enabled", havingValue = "true")
    MemberIdentityDisabler cognitoIdentityDisabler(CognitoIdentityProviderClient client,
            @Value("${bidflow.cognito.issuer-uri}") String issuer) {
        String userPoolId = pool(issuer).id();
        return subject -> {
            try {
                client.adminDisableUser(request -> request.userPoolId(userPoolId).username(subject));
            } catch (UserNotFoundException alreadyAbsent) {
                // An already removed identity cannot authenticate again.
            }
        };
    }

    private static Pool pool(String issuer) {
        var match = ISSUER.matcher(issuer);
        if (!match.matches()) throw new IllegalArgumentException("Account withdrawal requires a Cognito User Pool issuer");
        return new Pool(match.group(1), match.group(2));
    }

    private record Pool(String region, String id) {}
}
