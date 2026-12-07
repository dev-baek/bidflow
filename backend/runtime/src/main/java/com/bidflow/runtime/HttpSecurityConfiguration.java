package com.bidflow.runtime;

import com.bidflow.application.listing.CutoverProof;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

@Configuration
@Profile("local")
class LocalHttpSecurityConfiguration {
    @Bean
    LocalActorAuthenticationFilter localActorAuthenticationFilter() {
        return new LocalActorAuthenticationFilter();
    }

    @Bean
    SecurityFilterChain localSecurityFilterChain(HttpSecurity http, LocalActorAuthenticationFilter actorFilter) throws Exception {
        ApiSecurityErrorHandler errors = new ApiSecurityErrorHandler();
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(configuration -> configuration.authenticationEntryPoint(errors).accessDeniedHandler(errors))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers("/actuator/health/**").permitAll()
                        .requestMatchers("/ws").permitAll()
                        .requestMatchers(HttpMethod.GET, CutoverProof.RETIREMENT_PATH).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/listings/**", "/api/v1/auctions/**").permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(actorFilter, AnonymousAuthenticationFilter.class)
                .build();
    }
}

@Configuration
@Profile("!local")
@ConditionalOnProperty(prefix = "bidflow.cognito", name = "issuer-uri")
class CognitoJwtDecoderConfiguration {
    @Bean
    JwtDecoder cognitoJwtDecoder(@Value("${bidflow.cognito.issuer-uri}") String issuerUri,
            @Value("${bidflow.cognito.client-id}") String clientId) {
        NimbusJwtDecoder decoder = (NimbusJwtDecoder) JwtDecoders.fromIssuerLocation(issuerUri);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuerUri), new CognitoAccessTokenValidator(clientId)));
        return decoder;
    }
}

@Configuration
@Profile("!local")
class CognitoHttpSecurityConfiguration {
    @Bean
    SecurityFilterChain cognitoSecurityFilterChain(HttpSecurity http, ObjectProvider<JwtDecoder> decoder,
            Environment environment) throws Exception {
        ApiSecurityErrorHandler errors = new ApiSecurityErrorHandler();
        if (environment.matchesProfiles("verification")) http.cors(Customizer.withDefaults());
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(configuration -> configuration.authenticationEntryPoint(errors).accessDeniedHandler(errors));
        if (decoder.getIfAvailable() == null) {
            return http.authorizeHttpRequests(authorize -> authorize
                    .requestMatchers("/actuator/health/**").permitAll()
                    .requestMatchers("/ws").permitAll()
                    .anyRequest().denyAll()).build();
        }
        return http
                .authorizeHttpRequests(authorize -> {
                    if (environment.matchesProfiles("catalog-aws")) {
                        // The controller verifies the dedicated Catalog-to-Auction proof, not a buyer token.
                        authorize.requestMatchers(HttpMethod.GET, CutoverProof.RETIREMENT_PATH).permitAll();
                    }
                    authorize.requestMatchers("/actuator/health/**", "/ws").permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/v1/listings/**", "/api/v1/auctions/**").permitAll()
                            .anyRequest().authenticated();
                })
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()))
                .build();
    }
}
