package org.aibi.common.time;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;

/**
 * The time zone of the deployment, {@code BI_TIME_ZONE} (架构 §2.8.6). Only for the "today" of relative report dates and
 * the query time in the footer of an exported report. Queries use the zone of their datasource, timestamps are UTC.
 *
 * <p>A type of its own instead of a {@link ZoneId} bean, so that it is not mistaken for a datasource's zone.
 */
public record ServerTimeZone(ZoneId zone) {

    private static final String HOW_TO_SET = "请把环境变量 BI_TIME_ZONE 设为 IANA 时区名称，如 Asia/Shanghai，区分大小写，"
            + "前后不能有空格；不能写 +08:00、GMT+8 这类偏移量，固定偏移量用 Etc/GMT-8（表示 UTC+8）";

    public ServerTimeZone {
        Objects.requireNonNull(zone, "zone");
    }

    /**
     * Only accepts region IDs, for both arguments: offsets have no daylight saving rules, and browsers do not know
     * all the forms that {@link ZoneId#of(String)} takes.
     *
     * @param configured    {@code BI_TIME_ZONE}; {@code null} or empty when not set. Blank is an error: taken for "not
     *                      set", it would silently mean UTC in a container
     * @param systemDefault used when {@code configured} is not set
     * @throws IllegalStateException for a zone that is not a known region ID
     */
    public static ServerTimeZone of(String configured, ZoneId systemDefault) {
        boolean fromSystem = configured == null || configured.isEmpty();
        String id = fromSystem ? systemDefault.getId() : configured;
        if (!ZoneId.getAvailableZoneIds().contains(id)) {
            throw new IllegalStateException(fromSystem
                    ? "没有设置 BI_TIME_ZONE，而系统默认时区“" + id + "”不是 IANA 时区名称。" + HOW_TO_SET
                    : "BI_TIME_ZONE 的值“" + id + "”不是可用的时区名称。" + HOW_TO_SET);
        }
        return new ServerTimeZone(ZoneId.of(id));
    }

    /** The calendar date in this zone at {@code now}. */
    public LocalDate today(Instant now) {
        return now.atZone(zone).toLocalDate();
    }
}
