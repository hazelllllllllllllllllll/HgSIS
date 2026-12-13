package org.hydrogen.reporting.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/**
 * {@code hydrogen-reporting} runs SQL Hydrogen did not write, so it may reach the database only through
 * the {@code sis_query} contract. It must never touch the privileged {@code hydrogen_app} pool, open a
 * raw driver connection, or read student entities from {@code hydrogen-domain}.
 */
class ReportingBoundaryArchitectureTest {

    private static final JavaClasses REPORTING = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("org.hydrogen.reporting");

    private static ArchRule boundary() {
        return noClasses()
                .that()
                .resideInAPackage("org.hydrogen.reporting..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.hydrogen.db.tenancy..",
                        "org.hydrogen.db.ops..",
                        "org.hydrogen.db.migration..",
                        "com.zaxxer.hikari..",
                        "java.sql..",
                        "javax.sql..",
                        "org.hydrogen.domain..",
                        "com.fasterxml.jackson..",
                        "jakarta.persistence..",
                        "org.hibernate..")
                .because("reporting reaches SQL Server only through the sis_query ReportingQueryExecutor contract");
    }

    @Test
    void theRuleSeesTheModuleSoItCannotPassVacuously() {
        assertThat(REPORTING.stream().map(c -> c.getName()))
                .contains(
                        "org.hydrogen.reporting.tsql.TsqlAllowlistValidator",
                        "org.hydrogen.reporting.engine.SqlEngineShapeVerifier",
                        "org.hydrogen.reporting.engine.ValidatedReportingRunner");
    }

    @Test
    void reportingNeverTouchesThePrivilegedPoolRawDriverOrDomain() {
        boundary().check(REPORTING);
    }
}
