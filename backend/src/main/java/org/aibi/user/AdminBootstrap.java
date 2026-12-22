package org.aibi.user;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.security.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * First start (PRD US-01, 架构 §2.11): when {@code app_user} is empty, creates an ADMIN from
 * {@code BI_ADMIN_USERNAME} / {@code BI_ADMIN_PASSWORD}. A missing or invalid variable stops startup with a
 * message naming it. Once any user exists the variables are ignored: nothing is overwritten or reset.
 *
 * <p>Order of 架构 §2.11: runs once every singleton exists, so after Flyway has migrated (the repository
 * depends on it), and before the web server starts listening, so no request arrives before the admin exists
 * and a failed start never opens the port. Not an {@code ApplicationRunner}: those run after the server
 * started. The display name is the username; the admin can change it later (#31).
 *
 * <p>The admin and its audit row are written in one transaction (架构 §2.13.2): when the audit insert fails, startup
 * fails, the table stays empty and the next start tries again.
 */
@Component
class AdminBootstrap implements SmartInitializingSingleton {

    static final String USERNAME_VARIABLE = "BI_ADMIN_USERNAME";
    static final String PASSWORD_VARIABLE = "BI_ADMIN_PASSWORD";

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final AdminBootstrapProperties properties;
    private final Clock clock;
    private final AuditRecorder audit;
    private final TransactionTemplate transactions;

    AdminBootstrap(UserRepository users, PasswordEncoder passwords, AdminBootstrapProperties properties, Clock clock,
            AuditRecorder audit, TransactionTemplate transactions) {
        this.users = users;
        this.passwords = passwords;
        this.properties = properties;
        this.clock = clock;
        this.audit = audit;
        this.transactions = transactions;
    }

    @Override
    public void afterSingletonsInstantiated() {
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
        User created = User.create(username, username, Role.ADMIN, passwords.encode(password), now);
        User admin = transactions.execute(status -> {
            User saved = users.save(created);
            audit.record(AuditEvent.of(AuditAction.USER_CREATED, AuditTargetType.USER, saved.id(), saved.username(),
                    Map.of("role", saved.role().name(), "bootstrap", true)));
            return saved;
        });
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
