package org.aibi.common.time;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The application clock (架构 §2.2 {@code common.time}). Code that needs "now" injects {@link Clock}
 * instead of calling {@code Instant.now()}, so tests can replace it with a {@code @Primary} clock they move.
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
