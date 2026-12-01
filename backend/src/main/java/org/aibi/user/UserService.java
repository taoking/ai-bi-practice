package org.aibi.user;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.DuplicateNameDetails;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * User management (PRD US-05, openapi tag {@code users}). Callers are ADMINs; the role check is on the
 * controller. Each method keeps the order of PRD §2.5 and the operation's description in openapi.yaml:
 * 404 → 409 {@code VERSION_CONFLICT} → 400 {@code SELF_OPERATION} → 409 {@code LAST_ADMIN}.
 *
 * <p>Changes reach the affected user on its next request: {@code auth.UserReloadFilter} reads role, enabled
 * and {@code session_epoch} every time (ADR-004 rule 7). Disable and password reset raise
 * {@code session_epoch}, which revokes all earlier sessions of the user.
 */
@Service
@Transactional
class UserService {

    static final String SELF_OPERATION_MESSAGE = "不能对自己执行此操作";
    /** PRD US-05: a user who still owns resources cannot be deleted; disabling is the alternative. */
    static final String IN_USE_MESSAGE = "该用户名下还有资源，不能删除，可以改为禁用该用户";
    private static final String FOREIGN_KEY_VIOLATION = "23503";

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final UserRepository users;
    private final UserQueries queries;
    private final PasswordEncoder passwords;
    private final Clock clock;
    private final ReferenceRegistry references;

    UserService(UserRepository users, UserQueries queries, PasswordEncoder passwords, Clock clock,
            ReferenceRegistry references) {
        this.users = users;
        this.queries = queries;
        this.passwords = passwords;
        this.clock = clock;
        this.references = references;
    }

    @Transactional(readOnly = true)
    public PageResult<UserResponse> list(PageQuery query) {
        return queries.list(query);
    }

    @Transactional(readOnly = true)
    public UserResponse get(long id) {
        return UserResponse.from(load(id));
    }

    /** Usernames are unique ignoring case: 409 {@code DUPLICATE_NAME}, also when two creates race. */
    public UserResponse create(UserRequests.Create request) {
        if (queries.usernameExists(request.username())) {
            throw duplicateUsername(null);
        }
        User user = User.create(request.username(), request.displayName().strip(), request.role(),
                passwords.encode(request.password()), now());
        User saved;
        try {
            saved = users.save(user);
        } catch (RuntimeException e) {
            // A concurrent create of the same name got past the check above; uq_app_user_username_lower stops it.
            if (hasCause(e, DuplicateKeyException.class)) {
                throw duplicateUsername(e);
            }
            throw e;
        }
        log.info("user created id={} role={}", saved.id(), saved.role());
        return UserResponse.from(saved);
    }

    /** Display name and role (PRD US-05); the username cannot change. */
    public UserResponse update(long id, UserRequests.Update request, CurrentUser actor) {
        User user = load(id);
        OptimisticLocks.requireVersion(request.version(), user.version());
        Role role = request.role();
        if (id == actor.id() && role != Role.ADMIN) {
            throw selfOperation("role");
        }
        if (isEnabledAdmin(user) && role != Role.ADMIN) {
            // The target was read before the lock; a concurrent change of it raises its version and the save
            // below fails with 409, so only the other admins need reading under the lock.
            queries.lockAdminChanges();
            requireAnotherEnabledAdmin(id);
        }
        User changed = user.withProfile(request.displayName().strip(), role, now());
        User saved = OptimisticLocks.save(() -> users.save(changed), () -> queries.findVersion(id),
                NotFoundDetails.ResourceType.USER);
        if (user.role() != saved.role()) {
            log.info("user role changed id={} from={} to={}", id, user.role(), saved.role());
        }
        return UserResponse.from(saved);
    }

    /**
     * 404 → deleting oneself 400 → owned resources 409 {@code RESOURCE_IN_USE} with {@code details.references}
     * → 409 {@code LAST_ADMIN} (数据模型 §6, PRD US-05).
     */
    public void delete(long id, CurrentUser actor) {
        // Lock before reading: delete has no version, so the target must be read under the lock (see disable).
        queries.lockAdminChanges();
        User user = load(id);
        if (id == actor.id()) {
            throw selfOperation("id");
        }
        references.requireUnreferenced(ReferencedType.USER, id, IN_USE_MESSAGE);
        if (isEnabledAdmin(user)) {
            requireAnotherEnabledAdmin(id);
        }
        try {
            users.deleteById(id);
        } catch (DataIntegrityViolationException e) {
            // A resource was given to this user after the check above: the owner_id foreign key (ON DELETE RESTRICT)
            // stops the delete. Without the list, as US-72's fallback (架构 §2.5.4, delete direction).
            if (isForeignKeyViolation(e)) {
                throw new ApiException(ErrorCode.RESOURCE_IN_USE, IN_USE_MESSAGE, ResourceInUseDetails.UNKNOWN,
                        java.util.Map.of(), e);
            }
            throw e;
        }
        log.info("user deleted id={}", id);
    }

    /** Action: no version needed, version + 1; every session of the user ends, the caller's own included. */
    public UserResponse resetPassword(long id, UserRequests.PasswordReset request) {
        load(id);
        String hash = passwords.encode(request.newPassword());
        requireUpdated(queries.resetPassword(id, hash, now()));
        log.info("password reset id={}", id);
        return UserResponse.from(load(id));
    }

    /** Action: version + 1 even when already enabled; earlier sessions stay revoked (session_epoch unchanged). */
    public UserResponse enable(long id) {
        load(id);
        requireUpdated(queries.enable(id, now()));
        log.info("user enabled id={}", id);
        return UserResponse.from(load(id));
    }

    /** Action: version + 1 and session_epoch + 1, also when already disabled. */
    public UserResponse disable(long id, CurrentUser actor) {
        // 数据模型 §3.1: lock first, then read the target and count. Disable compares no version, so a target read
        // before the lock could be enabled or promoted concurrently and then disabled here, leaving no enabled
        // ADMIN (PR #74 review). Under READ COMMITTED the reads after the lock see every committed change.
        queries.lockAdminChanges();
        User user = load(id);
        if (id == actor.id()) {
            throw selfOperation("id");
        }
        if (isEnabledAdmin(user)) {
            requireAnotherEnabledAdmin(id);
        }
        requireUpdated(queries.disable(id, now()));
        log.info("user disabled id={}", id);
        return UserResponse.from(load(id));
    }

    private User load(long id) {
        return users.findById(id).orElseThrow(UserService::notFound);
    }

    private static boolean isEnabledAdmin(User user) {
        return user.role() == Role.ADMIN && user.enabled();
    }

    /** 409 {@code LAST_ADMIN} when no other enabled ADMIN would remain; call with the admin lock held. */
    private void requireAnotherEnabledAdmin(long id) {
        if (queries.countEnabledAdminsExcept(id) == 0) {
            throw new ApiException(ErrorCode.LAST_ADMIN);
        }
    }

    /** The row disappeared between the read and the update: deleted concurrently. */
    private static void requireUpdated(int rows) {
        if (rows == 0) {
            throw notFound();
        }
    }

    private Instant now() {
        // timestamptz keeps microseconds; truncating here makes the response equal to what a later read returns.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.USER));
    }

    private static ApiException duplicateUsername(Throwable cause) {
        return new ApiException(ErrorCode.DUPLICATE_NAME, "用户名已存在", DuplicateNameDetails.USERNAME,
                java.util.Map.of(), cause);
    }

    private static ValidationFailedException selfOperation(String field) {
        return new ValidationFailedException(List.of(
                new FieldErrorItem(field, FieldErrorItem.SELF_OPERATION, SELF_OPERATION_MESSAGE)));
    }

    private static boolean isForeignKeyViolation(Throwable e) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql && FOREIGN_KEY_VIOLATION.equals(sql.getSQLState())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }
}
