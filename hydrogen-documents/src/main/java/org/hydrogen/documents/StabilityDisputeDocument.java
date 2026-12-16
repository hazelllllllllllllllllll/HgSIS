package org.hydrogen.documents;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * Pure-JVM value object for the statutory McKinney-Vento Written Explanation &amp; Notice of Appeal Rights
 * PDF ({@code 42 U.S.C. 11432(g)(3)(E)}).
 *
 * <p>Decrypted rationale text lives strictly in transient JVM memory for PDF rendering and is never
 * persisted in unsealed cumulative files ({@code 42 U.S.C. 11432(g)(3)(G)}).
 */
public record StabilityDisputeDocument(
        DistrictHeader district,
        long disputeId,
        long stabilityCaseId,
        String studentFullName,
        String studentSisId,
        String gradeLevel,
        String schoolOfOriginName,
        String disputeStage,
        LocalDate openedOn,
        LocalDate writtenExplanationIssuedOn,
        boolean pendingEnrollmentEnforced,
        boolean pendingTransportEnforced,
        String writtenRationale,
        String liaisonName,
        String liaisonContact,
        String isdCoordinatorName,
        String isdCoordinatorContact,
        String mdeStateCoordinatorContact,
        Instant generatedAt) {

    public StabilityDisputeDocument {
        Objects.requireNonNull(district, "district");
        studentFullName = studentFullName == null ? "" : studentFullName.strip();
        studentSisId = studentSisId == null ? "" : studentSisId.strip();
        gradeLevel = gradeLevel == null ? "" : gradeLevel.strip();
        schoolOfOriginName = schoolOfOriginName == null ? "" : schoolOfOriginName.strip();
        disputeStage = disputeStage == null ? "district_review" : disputeStage.strip();
        writtenRationale = writtenRationale == null ? "" : writtenRationale.strip();
        liaisonName = liaisonName == null ? "" : liaisonName.strip();
        liaisonContact = liaisonContact == null ? "" : liaisonContact.strip();
        isdCoordinatorName = isdCoordinatorName == null ? "" : isdCoordinatorName.strip();
        isdCoordinatorContact = isdCoordinatorContact == null ? "" : isdCoordinatorContact.strip();
        mdeStateCoordinatorContact = mdeStateCoordinatorContact == null || mdeStateCoordinatorContact.isBlank()
                ? "Michigan Department of Education — Homeless Education State Coordinator (517-241-6977)"
                : mdeStateCoordinatorContact.strip();
        generatedAt = generatedAt == null ? Instant.now() : generatedAt;
    }
}
