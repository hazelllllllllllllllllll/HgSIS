package org.hydrogen;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** A properties record is logged by Spring Boot's binder errors and by anyone debugging; it must not carry the passwords. */
class HydrogenTenancyPropertiesTest {

    @Test
    void theSingleDistrictRecordNeverPrintsItsPassword() {
        var single = new HydrogenTenancyProperties.Single("lincoln", "Lincoln", Set.of("sis.example"),
                "jdbc:sqlserver://db:1433;databaseName=lincoln", null, "hydrogen_runtime", "s3cr3t-pw", false);

        assertThat(single.toString()).doesNotContain("s3cr3t-pw").contains("lincoln").contains("hydrogen_runtime");
    }

    @Test
    void aPasswordEmbeddedInTheJdbcUrlIsNotPrintedEither() {
        var single = new HydrogenTenancyProperties.Single("lincoln", "Lincoln", Set.of("sis.example"),
                "jdbc:sqlserver://db:1433;databaseName=lincoln;user=u;password=url-secret;", null, "u", "pw", false);

        assertThat(single.toString()).doesNotContain("url-secret");
    }

    @Test
    void theDatabaseRecordNeverPrintsItsPassword() {
        var database = new HydrogenTenancyProperties.Database(
                "jdbc:sqlserver://db:1433;databaseName=hydrogen_control", "control_user", "ctl-secret", 2);

        assertThat(database.toString()).doesNotContain("ctl-secret").contains("control_user");
    }

    @Test
    void thePropertiesAsAWholeStayFreeOfEveryPassword() {
        var multi = new HydrogenTenancyProperties.Multi(
                new HydrogenTenancyProperties.Database("jdbc:sqlserver://db/c", "c", "ctl-secret", null),
                new HydrogenTenancyProperties.Database("jdbc:sqlserver://db/o", "o", "ops-secret", null),
                java.time.Duration.ofSeconds(30));
        var all = new HydrogenTenancyProperties("multi", null, multi);

        assertThat(all.toString()).doesNotContain("ctl-secret").doesNotContain("ops-secret");
    }

    @Test
    void aNullPasswordPrintsWithoutThrowing() {
        var database = new HydrogenTenancyProperties.Database("jdbc:sqlserver://db/c", "c", null, null);

        assertThat(database.toString()).contains("jdbc:sqlserver://db/c");
    }
}
