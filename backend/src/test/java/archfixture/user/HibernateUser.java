package archfixture.user;

import org.hibernate.validator.constraints.Length;

/** Violates rule 5: depends on org.hibernate. */
public class HibernateUser {
    @Length(max = 3)
    String name;
}
