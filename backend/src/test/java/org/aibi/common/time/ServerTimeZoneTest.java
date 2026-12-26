package org.aibi.common.time;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** {@code BI_TIME_ZONE} (架构 §2.8.6, #582). */
class ServerTimeZoneTest {

    private static final ZoneId SYSTEM = ZoneId.of("Europe/Berlin");

    @ParameterizedTest
    @ValueSource(strings = {"Asia/Shanghai", "UTC", "Etc/GMT-8", "PRC"})
    void aKnownNameIsKeptAsItIs(String name) {
        assertThat(ServerTimeZone.of(name, SYSTEM).zone().getId()).isEqualTo(name);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void theSystemZoneIsUsedWhenNothingIsConfigured(String configured) {
        assertThat(ServerTimeZone.of(configured, SYSTEM).zone()).isEqualTo(SYSTEM);
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", " Asia/Shanghai", "Asia/Shanghai ", "asia/shanghai", "+08:00", "Z", "GMT+8", "UTC+8",
            "EST", "Asia/Shangai", "北京"})
    void anythingElseIsRefusedWithTheVariableTheValueAndWhatToWrite(String configured) {
        assertThatThrownBy(() -> ServerTimeZone.of(configured, SYSTEM)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BI_TIME_ZONE 的值“" + configured + "”").hasMessageContaining("如 Asia/Shanghai");
    }

    /** What the JVM makes of {@code TZ=CST-8}. */
    @ParameterizedTest
    @NullAndEmptySource
    void aSystemZoneWithoutANameIsRefusedToo(String configured) {
        assertThatThrownBy(() -> ServerTimeZone.of(configured, ZoneId.of("GMT+08:00")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("没有设置 BI_TIME_ZONE").hasMessageContaining("“GMT+08:00”");
    }

    /** New York: both sides of the midnights that begin and end the days on which the clocks change. */
    @ParameterizedTest
    @CsvSource({
            "Asia/Shanghai,    2026-06-30T17:00:00Z, 2026-07-01",
            "UTC,              2026-06-30T17:00:00Z, 2026-06-30",
            "America/New_York, 2026-03-08T04:59:59Z, 2026-03-07",
            "America/New_York, 2026-03-08T05:00:00Z, 2026-03-08",
            "America/New_York, 2026-03-09T03:59:59Z, 2026-03-08",
            "America/New_York, 2026-03-09T04:00:00Z, 2026-03-09",
            "America/New_York, 2026-11-01T03:59:59Z, 2026-10-31",
            "America/New_York, 2026-11-01T04:00:00Z, 2026-11-01",
            "America/New_York, 2026-11-02T04:59:59Z, 2026-11-01",
            "America/New_York, 2026-11-02T05:00:00Z, 2026-11-02"})
    void todayIsTheDateInTheZone(String zone, Instant now, LocalDate expected) {
        assertThat(ServerTimeZone.of(zone, SYSTEM).today(now)).isEqualTo(expected);
    }
}
