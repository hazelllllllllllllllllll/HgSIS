package org.hydrogen.showcase;

import java.util.Objects;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Showcase Seeder Part 3: scales District A to a ~750-student living district and populates
 * modern Waves 4-8 + V064-V099 modules (Digital Forms, OLR Custom Forms, Behavior V099 chips/triggers,
 * Hall Passes, Two-Way Family Messaging &amp; Digests, Conferences, PBIS Store &amp; CICO, MTSS Groups &amp;
 * Data Sync Hub, Lockers &amp; Parking, Athletics &amp; MHSAA Eligibility, Financial Rollover, Flex/WIN,
 * Master Schedule Solver, Charter School of Choice Lottery, Document Imaging, Graduation Audits,
 * Section 21f Virtual, CEPI/CRDC/Visual Reports, Kiosk Stations, OIDC/SAML SSO, Webhooks,
 * Outbound Rostering, and Historical Migration).
 *
 * <p>Strictly idempotent and safe to run repeatedly on startup.
 */
public final class ShowcaseModernFeaturesSeeder {

    private static final Logger log = LoggerFactory.getLogger(ShowcaseModernFeaturesSeeder.class);

    private ShowcaseModernFeaturesSeeder() {}

    public static void seed(DataSource ds) {
        Objects.requireNonNull(ds, "ds");
        long started = System.nanoTime();
        ShowcaseScaleAndDailySeeder.seed(ds);
        ShowcaseFormsBehaviorSupportSeeder.seed(ds);
        ShowcaseCampusAcademicsAdminSeeder.seed(ds);
        ShowcaseMultiSchoolCampusSeeder.seed(ds);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        log.info("ShowcaseModernFeaturesSeeder complete in {} ms", elapsedMs);
    }
}
