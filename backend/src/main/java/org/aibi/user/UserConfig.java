package org.aibi.user;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AdminBootstrapProperties.class)
class UserConfig {

    /**
     * BCrypt through {@code DelegatingPasswordEncoder}: hashes carry the {@code {bcrypt}} prefix, so the
     * algorithm can change later without touching stored hashes (PRD US-08, ADR-004 rule 14).
     */
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
