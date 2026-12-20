package org.aibi.datasource.privilege;

import java.util.ArrayList;
import java.util.List;

import org.aibi.datasource.privilege.MysqlGrant.Privilege;
import org.aibi.datasource.privilege.MysqlGrant.Privileges;
import org.aibi.datasource.privilege.MysqlGrant.Scope;

/** MariaDB SHOW GRANTS. Only retain data needed for classification, never the authentication tail. */
sealed interface MariaDbGrant {
    record Permissions(Privileges grant) implements MariaDbGrant {}
    record Roles(List<String> names, boolean direct, boolean admin) implements MariaDbGrant {}
    record DefaultRole() implements MariaDbGrant {}

    static MariaDbGrant parse(String line) {
        if (line == null) {
            throw new IllegalArgumentException();
        }
        Parser parser = new Parser(line);
        MariaDbGrant result = parser.grant();
        parser.expectEnd();
        return result;
    }

    final class Parser extends MysqlGrant.Cursor {
        Parser(String line) {
            super(line);
        }

        @Override
        String identifier() {
            return quoted(peek() == '\'' ? '\'' : '`');
        }

        // Only grants to user@host need SET ROLE. An active default role can expose nested grants already.
        boolean recipient() {
            if (keyword("PUBLIC")) {
                return false;
            }
            identifier();
            if (symbol('@')) {
                identifier();
                return true;
            }
            return false;
        }

        MariaDbGrant grant() {
            if (keyword("SET")) {
                expectKeyword("DEFAULT");
                expectKeyword("ROLE");
                identifier();
                expectKeyword("FOR");
                account();
                return new DefaultRole();
            }
            expectKeyword("GRANT");
            if (peek() == '`' || peek() == '\'') {
                List<String> roles = new ArrayList<>();
                do {
                    roles.add(identifier());
                } while (symbol(','));
                expectKeyword("TO");
                boolean direct = recipient();
                boolean admin = keyword("WITH");
                if (admin) {
                    expectKeyword("ADMIN");
                    expectKeyword("OPTION");
                }
                return new Roles(List.copyOf(roles), direct, admin);
            }
            List<Privilege> privileges = new ArrayList<>();
            do {
                privileges.add(privilege());
            } while (symbol(','));
            expectKeyword("ON");
            Scope scope = scope();
            expectKeyword("TO");
            recipient();
            if (keyword("IDENTIFIED")) {
                authentication();
            }
            if (keyword("REQUIRE")) {
                requirements();
            }
            boolean grantOption = keyword("WITH") && options();
            return new Permissions(new Privileges(List.copyOf(privileges), scope, grantOption));
        }

        private void authentication() {
            if (keyword("BY")) {
                expectKeyword("PASSWORD");
                quoted('\'');
                return;
            }
            expectKeyword("VIA");
            do {
                if (peek() == '`') {
                    identifier();
                } else {
                    word();
                }
                if (keyword("USING")) {
                    quoted('\'');
                }
            } while (keyword("OR"));
        }

        private void requirements() {
            if (keyword("NONE") || keyword("SSL") || keyword("X509")) {
                return;
            }
            boolean required = true;
            while (keyword("ISSUER") || keyword("SUBJECT") || keyword("CIPHER")) {
                quoted('\'');
                required = keyword("AND");
            }
            if (required) {
                throw new IllegalArgumentException();
            }
        }

        private boolean options() {
            boolean grant = keyword("GRANT");
            if (grant) {
                expectKeyword("OPTION");
            }
            boolean limits = false;
            while (true) {
                boolean decimal = keyword("MAX_STATEMENT_TIME");
                if (!decimal && !keyword("MAX_QUERIES_PER_HOUR") && !keyword("MAX_UPDATES_PER_HOUR")
                        && !keyword("MAX_CONNECTIONS_PER_HOUR") && !keyword("MAX_USER_CONNECTIONS")) {
                    break;
                }
                digits();
                if (decimal && symbol('.')) {
                    digits();
                }
                limits = true;
            }
            if (!grant && !limits) {
                throw new IllegalArgumentException();
            }
            return grant;
        }

        private void digits() {
            if (!word().matches("[0-9]+")) {
                throw new IllegalArgumentException();
            }
        }
    }
}
