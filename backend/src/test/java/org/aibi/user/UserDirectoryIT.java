package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.aibi.TestcontainersConfig;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** {@link UserDirectory#findDisplayNames} against the real {@code app_user} (PRD §2.8, PR #80 review). */
@SpringBootTest
@Import(TestcontainersConfig.class)
class UserDirectoryIT {

    @Autowired
    UserDirectory directory;

    @Autowired
    JdbcClient jdbc;

    @Test
    void displayNamesByIdWithoutMissingIds() {
        long first = insertUser("显示名 一");
        long second = insertUser("Second");
        long missing = -1;

        Map<Long, String> names = directory.findDisplayNames(List.of(first, second, missing, first));

        assertThat(names).containsOnly(Map.entry(first, "显示名 一"), Map.entry(second, "Second"));
    }

    @Test
    void onlyMissingIdsGiveAnEmptyMap() {
        assertThat(directory.findDisplayNames(List.of(-1L, -2L))).isEmpty();
        assertThat(directory.findDisplayNames(List.of())).isEmpty();
    }

    private long insertUser(String displayName) {
        String username = "dir" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, 'VIEWER', true, '{noop}x', now(), now(), now()) RETURNING id""")
                .params(username, displayName).query(Long.class).single();
    }
}
