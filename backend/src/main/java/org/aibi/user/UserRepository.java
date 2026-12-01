package org.aibi.user;

import java.util.Optional;

import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.ListCrudRepository;

/** Spring Data JDBC repository of the user aggregate (ADR-005). */
interface UserRepository extends ListCrudRepository<User, Long> {

    /** Login lookup: usernames are unique and compared ignoring case (US-02, {@code uq_app_user_username_lower}). */
    @Query("SELECT * FROM app_user WHERE lower(username) = lower(:username)")
    Optional<User> findByUsernameIgnoreCase(String username);
}
