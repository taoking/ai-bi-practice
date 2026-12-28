package org.aibi.user;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.DuplicateNameDetails;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.IntegrityViolations;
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
 * User management (PRD US-05, openapi tag {@code users}). Callers are ADMINs, for {@link #listSelectable}
 * EDITORs too; the role check is on the controller. Each method keeps the order of PRD §2.5 and the operation's
 * description in openapi.yaml:
 * 404 → 409 {@code VERSION_CONFLICT} → 400 {@code SELF_OPERATION} → 409 {@code LAST_ADMIN}.
 *
 * <p>Changes reach the affected user on its next request: {@code auth.UserReloadFilter} reads role, enabled
 * and {@code session_epoch} every time (ADR-004 rule 7). Disable and password reset raise
 * {@code session_epoch}, which revokes all earlier sessions of the user.
 *
 * <p>Every successful write adds exactly one audit row in the same transaction (架构 §2.13.2). It is recorded after
 * the business statements and outside the blocks that translate their constraint violations: a failing audit insert
 * rolls the write back and stays a 500.
 */
@Service
@Transactional
class UserService {

    static final String SELF_OPERATION_MESSAGE = "不能对自己执行此操作";
    /** PRD US-05: a user who still owns resources cannot be deleted; disabling is the alternative. */
    static final String IN_USE_MESSAGE = "该用户名下还有资源，不能删除，可以改为禁用该用户";
    /** The {@code owner_id} foreign keys of the resource tables, ON DELETE RESTRICT (数据模型 §6). */
    private static final Set<String> OWNER_FOREIGN_KEYS = Set.of("fk_datasource_owner_id", "fk_dataset_owner_id",
            "fk_chart_owner_id", "fk_dashboard_owner_id", "fk_report_owner_id");

    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final UserRepository users;
    private final UserQueries queries;
    private final PasswordEncoder passwords;
    private final Clock clock;
    private final ReferenceRegistry references;
    private final AuditRecorder audit;

    UserService(UserRepository users, UserQueries queries, PasswordEncoder passwords, Clock clock,
            ReferenceRegistry references, AuditRecorder audit) {
        this.users = users;
        this.queries = queries;
        this.passwords = passwords;
        this.clock = clock;
        this.references = references;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public PageResult<UserResponse> list(PageQuery query) {
        return queries.list(query);
    }

    @Transactional(readOnly = true)
    public PageResult<SelectableUser> listSelectable(PageQuery query) {
        return queries.listSelectable(query);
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
        recordAudit(AuditAction.USER_CREATED, saved, Map.of("role", saved.role().name()));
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
        recordUpdate(user, saved);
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
        references.requireUnreferenced(ReferencedType.USER, id, actor, IN_USE_MESSAGE);
        if (isEnabledAdmin(user)) {
            requireAnotherEnabledAdmin(id);
        }
        try {
            users.deleteById(id);
        } catch (DataIntegrityViolationException e) {
            // A resource was given to this user after the check above: the owner_id foreign key (ON DELETE RESTRICT)
            // stops the delete. Without the list, as US-72's fallback (架构 §2.5.4, delete direction).
            if (IntegrityViolations.isForeignKeyViolation(e, OWNER_FOREIGN_KEYS)) {
                throw new ApiException(ErrorCode.RESOURCE_IN_USE, IN_USE_MESSAGE, ResourceInUseDetails.UNKNOWN,
                        Map.of(), e);
            }
            throw e;
        }
        recordAudit(AuditAction.USER_DELETED, user, Map.of());
        log.info("user deleted id={}", id);
    }

    /** Action: no version needed, version + 1; every session of the user ends, the caller's own included. */
    public UserResponse resetPassword(long id, UserRequests.PasswordReset request) {
        User user = load(id);
        String hash = passwords.encode(request.newPassword());
        requireUpdated(queries.resetPassword(id, hash, now()));
        recordAudit(AuditAction.USER_PASSWORD_RESET, user, Map.of());
        log.info("password reset id={}", id);
        return UserResponse.from(load(id));
    }

    /** Action: version + 1 even when already enabled; earlier sessions stay revoked (session_epoch unchanged). */
    public UserResponse enable(long id) {
        User user = load(id);
        requireUpdated(queries.enable(id, now()));
        recordAudit(AuditAction.USER_ENABLED, user, Map.of());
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
        recordAudit(AuditAction.USER_DISABLED, user, Map.of());
        log.info("user disabled id={}", id);
        return UserResponse.from(load(id));
    }

    /** One row per save: a role change is {@code USER_ROLE_CHANGED} even when the display name changed as well. */
    private void recordUpdate(User before, User after) {
        List<String> changedFields = new ArrayList<>();
        if (!before.displayName().equals(after.displayName())) {
            changedFields.add("displayName");
        }
        if (before.role() == after.role()) {
            recordAudit(AuditAction.USER_UPDATED, after, Map.of("changedFields", changedFields));
            return;
        }
        changedFields.add("role");
        recordAudit(AuditAction.USER_ROLE_CHANGED, after, Map.of("changedFields", changedFields,
                "roleFrom", before.role().name(), "roleTo", after.role().name()));
    }

    /** The target name is the username, which never changes (openapi {@code AuditTarget.name}). */
    private void recordAudit(AuditAction action, User target, Map<String, Object> details) {
        audit.record(AuditEvent.of(action, AuditTargetType.USER, target.id(), target.username(), details));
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
                Map.of(), cause);
    }

    private static ValidationFailedException selfOperation(String field) {
        return new ValidationFailedException(List.of(
                new FieldErrorItem(field, FieldErrorItem.SELF_OPERATION, SELF_OPERATION_MESSAGE)));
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
