package org.aibi.user;

import jakarta.validation.Valid;

import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortWhitelist;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /api/users/**} (openapi tag {@code users}, PRD US-05). Every operation is {@code x-roles: [ADMIN]} except
 * {@code listSelectableUsers} (US-98), all are {@code x-owner-check: false}.
 */
@RestController
public class UserController {

    private final UserService service;

    UserController(UserService service) {
        this.service = service;
    }

    /** {@code listUsers}. */
    @AdminOnly
    @GetMapping("/api/users")
    PageResult<UserResponse> list(@SortWhitelist(UserSort.class) PageQuery query) {
        return service.list(query);
    }

    /** {@code createUser}: 201. */
    @AdminOnly
    @PostMapping(path = "/api/users", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ResponseEntity<UserResponse> create(@Valid @RequestBody UserRequests.Create body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(body));
    }

    /** {@code listSelectableUsers}: whom an owner may put on a visibility list. */
    @EditorOrAdmin
    @GetMapping("/api/users/options")
    PageResult<SelectableUser> options(@SortWhitelist(value = SelectableUserSort.class, defaultSort = "username,asc",
            fixed = true, defaultSize = 50) PageQuery query) {
        return service.listSelectable(query);
    }

    /** {@code getUser}. */
    @AdminOnly
    @GetMapping("/api/users/{id}")
    UserResponse get(@PathVariable("id") long id) {
        return service.get(id);
    }

    /** {@code updateUser}. */
    @AdminOnly
    @PutMapping(path = "/api/users/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    UserResponse update(@PathVariable("id") long id, @Valid @RequestBody UserRequests.Update body,
            @AuthenticationPrincipal CurrentUser user) {
        return service.update(id, body, user);
    }

    /** {@code deleteUser}: 204. */
    @AdminOnly
    @DeleteMapping("/api/users/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> delete(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        service.delete(id, user);
        return ResponseEntity.noContent().build();
    }

    /** {@code resetUserPassword}. */
    @AdminOnly
    @PostMapping(path = "/api/users/{id}/reset-password", consumes = MediaType.APPLICATION_JSON_VALUE)
    UserResponse resetPassword(@PathVariable("id") long id, @Valid @RequestBody UserRequests.PasswordReset body) {
        return service.resetPassword(id, body);
    }

    /** {@code enableUser}. */
    @AdminOnly
    @PostMapping("/api/users/{id}/enable")
    UserResponse enable(@PathVariable("id") long id) {
        return service.enable(id);
    }

    /** {@code disableUser}. */
    @AdminOnly
    @PostMapping("/api/users/{id}/disable")
    UserResponse disable(@PathVariable("id") long id, @AuthenticationPrincipal CurrentUser user) {
        return service.disable(id, user);
    }
}
