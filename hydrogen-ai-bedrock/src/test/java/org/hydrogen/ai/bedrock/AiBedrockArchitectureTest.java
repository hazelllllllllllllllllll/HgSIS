package org.hydrogen.ai.bedrock;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

class AiBedrockArchitectureTest {

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("org.hydrogen.ai.bedrock");

    @Test
    void mustNotDependOnJackson2() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("com.fasterxml.jackson..")
                .because("Hydrogen uses Jackson 3 (tools.jackson.*) exclusively")
                .check(MAIN_CLASSES);
    }

    @Test
    void mustNotDependOnJdbcOrSql() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("java.sql..", "javax.sql..")
                .because("hydrogen-ai-bedrock delegates SQL execution through ReportingQueryExecutor, never JDBC")
                .check(MAIN_CLASSES);
    }

    @Test
    void mustNotDependOnJpaOrHibernate() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("jakarta.persistence..", "javax.persistence..", "org.hibernate..")
                .because("Hydrogen prohibits JPA/Hibernate across all modules")
                .check(MAIN_CLASSES);
    }

    @Test
    void mustNotDependOnHydrogenDomainDbOrOtherSiblings() {
        noClasses()
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(
                        "org.hydrogen.domain..",
                        "org.hydrogen.db..",
                        "org.hydrogen.web..",
                        "org.hydrogen.worker..",
                        "org.hydrogen.hub..",
                        "org.hydrogen.voice..")
                .because("hydrogen-ai-bedrock is a separable provider module depending only on hydrogen-spi and hydrogen-reporting")
                .check(MAIN_CLASSES);
    }
}
