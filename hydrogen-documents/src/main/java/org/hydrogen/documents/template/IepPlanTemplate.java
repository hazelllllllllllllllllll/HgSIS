package org.hydrogen.documents.template;

import static org.hydrogen.documents.template.TemplateFormatters.appendMasthead;
import static org.hydrogen.documents.template.TemplateFormatters.closeDocument;
import static org.hydrogen.documents.template.TemplateFormatters.esc;
import static org.hydrogen.documents.template.TemplateFormatters.escOrDash;
import static org.hydrogen.documents.template.TemplateFormatters.formatDate;
import static org.hydrogen.documents.template.TemplateFormatters.openDocument;

import java.util.Objects;
import org.hydrogen.documents.IepPlanDocument;
import org.hydrogen.documents.StudentHeader;

/**
 * Precompiled XHTML template for {@code IEP} (and Section 504 educational accommodation plans).
 */
public final class IepPlanTemplate {

    public String render(IepPlanDocument doc) {
        Objects.requireNonNull(doc, "document");
        StringBuilder sb = new StringBuilder(4096);
        String planTitle = doc.planKind().displayTitle();
        openDocument(sb, planTitle);

        appendMasthead(sb, doc.district());
        sb.append("<div class=\"plan-title\">").append(esc(planTitle)).append("</div>\n");

        StudentHeader student = doc.student();
        sb.append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Student:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.legalFullName())).append("</td>")
                .append("<td class=\"label\">SIS ID / UIC:</td>")
                .append("<td class=\"val\">").append(escOrDash(student.sisId()))
                .append(" / ").append(escOrDash(student.stateUic())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Date of Birth / Grade:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(student.birthDate())))
                .append(" (Grade ").append(escOrDash(student.gradeLevel())).append(")</td>")
                .append("<td class=\"label\">Case Manager:</td>")
                .append("<td class=\"val\">").append(escOrDash(doc.caseManagerName())).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Plan Status:</td>")
                .append("<td class=\"val\">").append(esc(doc.planStatus())).append("</td>")
                .append("<td class=\"label\">Plan Meeting Date:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(doc.meetingDate()))).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Annual Review Due:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(doc.annualReviewDueDate()))).append("</td>")
                .append("<td class=\"label\">Re-evaluation Due:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(doc.reevaluationDueDate()))).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");

        appendEligibility(sb, doc.eligibility());
        appendMajorLifeActivities(sb, doc);
        appendPresentLevels(sb, doc.presentLevels());
        appendSpecialFactorsAndAssessment(sb, doc);
        appendAnnualGoals(sb, doc);
        appendAccommodations(sb, doc);
        appendRelatedServices(sb, doc);
        appendTransitionPlan(sb, doc.transitionPlan());
        appendTeamSignatures(sb, doc);

        sb.append("<div class=\"confidential-notice\">")
                .append("Confidential education record. Contains special education or Section 504 accommodation information; ")
                .append("release only as permitted under FERPA and IDEA.")
                .append("</div>\n");

        closeDocument(sb);
        return sb.toString();
    }

    private static void appendEligibility(StringBuilder sb, IepPlanDocument.EligibilitySummary elig) {
        if (elig == null) {
            return;
        }
        String primary = elig.effectivePrimaryEligibility();
        String additional = elig.effectiveAdditionalEligibilities().isEmpty()
                ? "None"
                : String.join("; ", elig.effectiveAdditionalEligibilities());
        String setting = elig.effectiveInstructionalSetting();
        String pctGenEd = elig.percentGeneralEducation() == null ? "-" : elig.percentGeneralEducation() + "%";
        String esyText = elig.extendedSchoolYearRequired() ? "Required" : "Not Required";
        if (!elig.esyRationale().isBlank()) {
            esyText = esyText + " - " + elig.esyRationale();
        }

        sb.append("<h2 class=\"section-heading\">Eligibility and Placement</h2>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Primary Eligibility:</td>")
                .append("<td class=\"val\">").append(escOrDash(primary)).append("</td>")
                .append("<td class=\"label\">Additional Eligibility:</td>")
                .append("<td class=\"val\">").append(esc(additional)).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Instructional Setting:</td>")
                .append("<td class=\"val\">").append(escOrDash(setting)).append("</td>")
                .append("<td class=\"label\">Time in General Ed:</td>")
                .append("<td class=\"val\">").append(esc(pctGenEd)).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Extended School Year:</td>")
                .append("<td class=\"val\">").append(esc(esyText)).append("</td>")
                .append("<td class=\"label\">Specialized Transport:</td>")
                .append("<td class=\"val\">").append(elig.specializedTransportationRequired() ? "Required" : "Not Required").append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">REED Date:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(elig.reedDate()))).append("</td>")
                .append("<td class=\"label\">MET Date:</td>")
                .append("<td class=\"val\">").append(esc(formatDate(elig.metDate()))).append("</td>")
                .append("</tr>\n")
                .append("</table>\n");
    }

    private static void appendMajorLifeActivities(StringBuilder sb, IepPlanDocument doc) {
        if (doc.majorLifeActivities().isEmpty()) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Section 504 Substantially Limited Major Life Activities</h2>\n")
                .append("<div class=\"goal-box\">\n")
                .append("  <div class=\"goal-field\"><strong>Major Life Activities:</strong> ")
                .append(esc(String.join("; ", doc.majorLifeActivities())))
                .append("</div>\n")
                .append("</div>\n");
    }

    private static void appendPresentLevels(StringBuilder sb, String presentLevels) {
        if (presentLevels.isBlank()) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Present Levels of Academic Achievement and Functional Performance</h2>\n")
                .append("<div class=\"goal-box\">");
        String[] lines = presentLevels.replace("\r\n", "\n").split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append("<br />");
            }
            sb.append(esc(lines[i]));
        }
        sb.append("</div>\n");
    }

    private static void appendSpecialFactorsAndAssessment(StringBuilder sb, IepPlanDocument doc) {
        boolean hasFactors = !doc.specialFactors().isEmpty();
        boolean hasPathway = !doc.stateAssessmentPathway().isBlank();
        boolean hasAids = !doc.supplementaryAids().isEmpty();
        if (!hasFactors && !hasPathway && !hasAids) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Special Factors, State Assessment, and Supplementary Aids</h2>\n");
        if (hasFactors) {
            sb.append("<table class=\"grid\">\n")
                    .append("  <thead><tr>")
                    .append("<th scope=\"col\" style=\"width:34%;\">IDEA Special Factor</th>")
                    .append("<th scope=\"col\" style=\"width:12%;\">Applies</th>")
                    .append("<th scope=\"col\" style=\"width:54%;\">Consideration / Notes</th>")
                    .append("</tr></thead>\n")
                    .append("  <tbody>\n");
            for (IepPlanDocument.SpecialFactorItem factor : doc.specialFactors()) {
                sb.append("    <tr>")
                        .append("<td><strong>").append(esc(factor.factorLabel())).append("</strong></td>")
                        .append("<td>").append(factor.applicable() ? "Yes" : "No").append("</td>")
                        .append("<td>").append(escOrDash(factor.rationale())).append("</td>")
                        .append("</tr>\n");
            }
            sb.append("  </tbody>\n</table>\n");
        }
        if (hasPathway || hasAids) {
            sb.append("<table class=\"grid kv\">\n");
            if (hasPathway) {
                sb.append("  <tr>")
                        .append("<td class=\"label\">State Assessment Pathway:</td>")
                        .append("<td colspan=\"3\">").append(esc(doc.stateAssessmentPathway())).append("</td>")
                        .append("</tr>\n");
            }
            if (hasAids) {
                sb.append("  <tr>")
                        .append("<td class=\"label\">Supplementary Aids &amp; Services:</td>")
                        .append("<td colspan=\"3\">").append(esc(String.join("; ", doc.supplementaryAids()))).append("</td>")
                        .append("</tr>\n");
            }
            sb.append("</table>\n");
        }
    }

    private static void appendAnnualGoals(StringBuilder sb, IepPlanDocument doc) {
        if (doc.annualGoals().isEmpty()) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Measurable Annual Goals</h2>\n");
        for (IepPlanDocument.AnnualGoal goal : doc.annualGoals()) {
            sb.append("<div class=\"goal-box\">\n")
                    .append("  <div class=\"goal-title\">Goal ").append(goal.goalNumber())
                    .append(" - ").append(esc(goal.domainArea())).append("</div>\n");
            appendGoalField(sb, "Baseline", goal.baseline());
            appendGoalField(sb, "Annual Goal", goal.measurableGoalText());
            appendGoalField(sb, "Mastery Criteria", goal.masteryCriteria());
            appendGoalField(sb, "Evaluation Method", goal.evaluationMethod());
            appendGoalField(sb, "Progress Schedule", goal.progressSchedule());
            appendGoalField(sb, "Academic Standard", goal.standardCode());
            appendGoalField(sb, "Responsible Staff", goal.responsibleRole());
            if (!goal.benchmarks().isEmpty()) {
                sb.append("  <div class=\"goal-field\"><strong>Short-Term Benchmarks / Objectives:</strong></div>\n")
                        .append("  <table class=\"grid\">\n")
                        .append("    <thead><tr>")
                        .append("<th scope=\"col\" style=\"width:8%;\">#</th>")
                        .append("<th scope=\"col\" style=\"width:44%;\">Objective / Benchmark</th>")
                        .append("<th scope=\"col\" style=\"width:22%;\">Target Criteria</th>")
                        .append("<th scope=\"col\" style=\"width:13%;\">Target Date</th>")
                        .append("<th scope=\"col\" style=\"width:13%;\">Status</th>")
                        .append("</tr></thead>\n")
                        .append("    <tbody>\n");
                for (IepPlanDocument.GoalBenchmark bench : goal.benchmarks()) {
                    String targetDateText = bench.targetDate() == null ? "-" : bench.targetDate().toString();
                    sb.append("      <tr>")
                            .append("<td>").append(bench.sequenceNumber()).append("</td>")
                            .append("<td>").append(esc(bench.benchmarkText())).append("</td>")
                            .append("<td>").append(escOrDash(bench.targetCriteria())).append("</td>")
                            .append("<td>").append(esc(targetDateText)).append("</td>")
                            .append("<td>").append(escOrDash(bench.statusLabel())).append("</td>")
                            .append("</tr>\n");
                }
                sb.append("    </tbody>\n  </table>\n");
            }
            sb.append("</div>\n");
        }
    }

    private static void appendTransitionPlan(StringBuilder sb, IepPlanDocument.TransitionSummary transition) {
        if (transition == null) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Secondary Transition Plan and Transfer of Rights</h2>\n")
                .append("<div class=\"goal-box\">\n");
        appendGoalField(sb, "Postsecondary Education / Training Goal", transition.postsecondaryEducationGoal());
        appendGoalField(sb, "Postsecondary Employment Goal", transition.postsecondaryEmploymentGoal());
        appendGoalField(sb, "Independent Living Goal", transition.independentLivingGoal());
        appendGoalField(sb, "Course of Study", transition.courseOfStudySummary());
        if (!transition.transitionAssessments().isEmpty()) {
            appendGoalField(sb, "Transition Assessments", String.join("; ", transition.transitionAssessments()));
        }
        if (!transition.agencyLinkages().isEmpty()) {
            appendGoalField(sb, "Agency Linkages", String.join("; ", transition.agencyLinkages()));
        }
        appendGoalField(
                sb,
                "Outside Agency Invitation Consent",
                transition.agencyInviteConsentObtained() ? "Obtained" : "Not Obtained / Not Applicable");
        String tor17 = transition.transferOfRightsAge17Notified()
                ? (transition.transferOfRightsNotifiedOn() != null
                        ? "Notified on " + transition.transferOfRightsNotifiedOn()
                        : "Notified")
                : (transition.transferOfRightsNotifiedOn() != null
                        ? "Notified on " + transition.transferOfRightsNotifiedOn()
                        : "Not Yet Notified");
        appendGoalField(sb, "Age 17 Transfer of Rights Notice", tor17);
        if (transition.rightsTransferredAt18On() != null) {
            appendGoalField(sb, "Age 18 Rights Transferred On", transition.rightsTransferredAt18On().toString());
        }
        if (transition.courtGuardianshipOnFile()) {
            appendGoalField(sb, "Court Guardianship on File", "Yes");
        }
        sb.append("</div>\n");
    }

    private static void appendGoalField(StringBuilder sb, String label, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        sb.append("  <div class=\"goal-field\"><strong>").append(esc(label)).append(":</strong> ")
                .append(esc(value)).append("</div>\n");
    }

    private static void appendAccommodations(StringBuilder sb, IepPlanDocument doc) {
        sb.append("<h2 class=\"section-heading\">Accommodations and Modifications</h2>\n");
        if (doc.accommodations().isEmpty()) {
            sb.append("<p>No classroom or testing accommodations recorded.</p>\n");
            return;
        }
        sb.append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th scope=\"col\" style=\"width:22%;\">Category</th>")
                .append("<th scope=\"col\" style=\"width:46%;\">Accommodation / Support</th>")
                .append("<th scope=\"col\" style=\"width:32%;\">Setting / Modification Notes</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");
        for (IepPlanDocument.AccommodationItem item : doc.accommodations()) {
            sb.append("    <tr>")
                    .append("<td><strong>").append(esc(item.category())).append("</strong></td>")
                    .append("<td>").append(esc(item.accommodation())).append("</td>")
                    .append("<td>").append(escOrDash(item.modificationOrSetting())).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendRelatedServices(StringBuilder sb, IepPlanDocument doc) {
        if (doc.relatedServices().isEmpty()) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Programs and Related Services</h2>\n")
                .append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th scope=\"col\" style=\"width:24%;\">Service</th>")
                .append("<th scope=\"col\" style=\"width:14%;\">Category</th>")
                .append("<th scope=\"col\" style=\"width:20%;\">Minutes / Frequency</th>")
                .append("<th scope=\"col\" style=\"width:20%;\">Service Dates</th>")
                .append("<th scope=\"col\" style=\"width:22%;\">Location / Provider</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");
        for (IepPlanDocument.RelatedService svc : doc.relatedServices()) {
            String amount = svc.minutesPerSession() + " min, " + svc.frequency();
            String dates = formatDate(svc.startDate()) + " to " + formatDate(svc.endDate());
            String locProvider = (svc.location() + (svc.providerRole().isBlank() ? "" : " / " + svc.providerRole())).strip();
            sb.append("    <tr>")
                    .append("<td>").append(esc(svc.serviceName())).append("</td>")
                    .append("<td>").append(esc(svc.serviceCategory())).append("</td>")
                    .append("<td>").append(esc(amount)).append("</td>")
                    .append("<td>").append(esc(dates)).append("</td>")
                    .append("<td>").append(escOrDash(locProvider)).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }

    private static void appendTeamSignatures(StringBuilder sb, IepPlanDocument doc) {
        if (doc.teamSignatures().isEmpty()) {
            return;
        }
        sb.append("<h2 class=\"section-heading\">Team Participation and Signatures</h2>\n")
                .append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th scope=\"col\" style=\"width:32%;\">Participant Name</th>")
                .append("<th scope=\"col\" style=\"width:34%;\">Role</th>")
                .append("<th scope=\"col\" style=\"width:16%;\">Attendance</th>")
                .append("<th scope=\"col\" style=\"width:18%;\">Date Signed</th>")
                .append("</tr></thead>\n")
                .append("  <tbody>\n");
        for (IepPlanDocument.TeamSignature sig : doc.teamSignatures()) {
            sb.append("    <tr>")
                    .append("<td>").append(esc(sig.participantName())).append("</td>")
                    .append("<td>").append(esc(sig.role())).append("</td>")
                    .append("<td>").append(sig.attended() ? "Present" : "Excused / Written Input").append("</td>")
                    .append("<td>").append(esc(formatDate(sig.signedDate()))).append("</td>")
                    .append("</tr>\n");
        }
        sb.append("  </tbody>\n</table>\n");
    }
}
