package org.aibi.user;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.aibi.common.security.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * First start (PRD US-01, 架构 §2.11): when {@code app_user} is empty, creates an ADMIN from
 * {@code BI_ADMIN_USERNAME} / {@code BI_ADMIN_PASSWORD}. A missing or invalid variable stops startup with a
 * message naming it. Once any user exists the variables are ignored: nothing is overwritten or reset.
 *
 * <p>Runs after Flyway (the repository needs the migrated schema). The display name is the username;
 * the admin can change it later (#31).
 */
@Component
class AdminBootstrap implements ApplicationRunner {

    static final String USERNAME_VARIABLE = "BI_ADMIN_USERNAME";
    static final String PASSWORD_VARIABLE = "BI_ADMIN_PASSWORD";

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final AdminBootstrapProperties properties;
    private final Clock clock;

    AdminBootstrap(UserRepository users, PasswordEncoder passwords, AdminBootstrapProperties properties, Clock clock) {
        this.users = users;
        this.passwords = passwords;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.count() > 0) {
            log.info("users exist, {} and {} are ignored", USERNAME_VARIABLE, PASSWORD_VARIABLE);
            return;
        }
        String username = properties.adminUsername();
        String password = properties.adminPassword();
        List<String> problems = new ArrayList<>();
        if (isBlank(username)) {
            problems.add("缺少环境变量 " + USERNAME_VARIABLE);
        } else if (!User.USERNAME.matcher(username).matches()) {
            problems.add(USERNAME_VARIABLE + " 不合规：用户名须为 3～32 位字母、数字、_、.、-");
        }
        if (isBlank(password)) {
            problems.add("缺少环境变量 " + PASSWORD_VARIABLE);
        } else {
            PasswordPolicy.violation(password).ifPresent(reason -> problems.add(PASSWORD_VARIABLE + " 不合规：" + reason));
        }
        if (!problems.isEmpty()) {
            String message = "元数据库里没有任何用户，无法创建初始管理员：" + String.join("；", problems);
            log.error(message);
            throw new AdminBootstrapException(message);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        User admin = users.save(User.create(username, username, Role.ADMIN, passwords.encode(password), now));
        log.info("initial admin created id={} username={}", admin.id(), admin.username());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Stops startup; the message names the variables to fix and never contains the password. */
    static class AdminBootstrapException extends IllegalStateException {

        AdminBootstrapException(String message) {
            super(message);
        }
    }
}
