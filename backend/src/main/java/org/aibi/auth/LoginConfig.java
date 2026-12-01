package org.aibi.auth;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LoginProperties.class)
class LoginConfig {

    @Bean
    LoginRateLimiter loginRateLimiter(LoginProperties properties, Clock clock) {
        return new LoginRateLimiter(properties, clock);
    }
}
