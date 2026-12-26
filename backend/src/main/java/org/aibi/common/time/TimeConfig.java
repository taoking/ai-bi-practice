package org.aibi.common.time;

import java.time.Clock;
import java.time.ZoneId;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AbstractDependsOnBeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The application clock (架构 §2.2 {@code common.time}) and the {@link ServerTimeZone}. Code that needs "now" injects
 * {@link Clock} instead of calling {@code Instant.now()}, so tests can replace it with a {@code @Primary} clock they
 * move. The clock stays in UTC whatever {@code BI_TIME_ZONE} says (架构 §2.8.6).
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfig {

    private static final Logger log = LoggerFactory.getLogger(TimeConfig.class);

    /** Configuration is checked before the metadata database is touched (架构 §2.11). */
    @Bean
    static AbstractDependsOnBeanFactoryPostProcessor dataSourceDependsOnServerTimeZone() {
        return new AbstractDependsOnBeanFactoryPostProcessor(DataSource.class, ServerTimeZone.class) {
        };
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    ServerTimeZone serverTimeZone(@Value("${bi.time-zone:}") String configured) {
        try {
            ServerTimeZone timeZone = ServerTimeZone.of(configured, ZoneId.systemDefault());
            log.info("server.time_zone timeZone={} source={}", timeZone.zone().getId(),
                    configured.isEmpty() ? "system" : "BI_TIME_ZONE");
            return timeZone;
        } catch (IllegalStateException e) {
            log.error(e.getMessage());
            throw e;
        }
    }
}
