package org.aibi.common.config;

import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Startup self-check of the metadata database account (架构 §1.2 "元数据库账号", §2.11): logs which role
 * the backend and Flyway connect as and whether it is a superuser. Warns only, never fails startup:
 * Testcontainers connects as a superuser in tests.
 */
final class MetadbRoleCheck {

    private static final Logger log = LoggerFactory.getLogger(MetadbRoleCheck.class);

    static final String QUERY = "SELECT current_user AS name, rolsuper FROM pg_roles WHERE rolname = current_user";

    private MetadbRoleCheck() {
    }

    static void run(DataSource dataSource) {
        Map<String, Object> role;
        try {
            role = new JdbcTemplate(dataSource).queryForMap(QUERY);
        } catch (DataAccessException e) {
            log.warn("metadb role check failed: {}", e.getMostSpecificCause().getMessage());
            return;
        }
        boolean superuser = Boolean.TRUE.equals(role.get("rolsuper"));
        log.info("metadb role={} superuser={}", role.get("name"), superuser);
        if (superuser) {
            log.warn("metadb connection uses a superuser");
        }
    }
}
