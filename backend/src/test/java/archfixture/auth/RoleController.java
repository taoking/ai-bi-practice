package archfixture.auth;

import archfixture.common.security.AdminOnly;
import archfixture.common.security.AnyRole;
import archfixture.common.security.PublicEndpoint;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoleController {
    /** Violates rule 6: no role annotation. */
    @GetMapping("/a")
    void noRole() {
    }

    /** Violates rule 6: two role annotations. */
    @AdminOnly
    @AnyRole
    @GetMapping("/b")
    void twoRoles() {
    }

    @AdminOnly
    @GetMapping("/c")
    void adminOnly() {
    }

    @PublicEndpoint
    @GetMapping("/d")
    void publicLogin() {
    }

    /** Not an endpoint, needs no annotation. */
    void helper() {
    }
}
