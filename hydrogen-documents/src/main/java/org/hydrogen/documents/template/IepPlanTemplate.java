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
        appendPresentLevels(sb, doc.presentLevels());
        appendAnnualGoals(sb, doc);
        appendAccommodations(sb, doc);
        appendRelatedServices(sb, doc);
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
        String additional = elig.additionalEligibilities().isEmpty()
                ? "None"
                : String.join("; ", elig.additionalEligibilities());
        String pctGenEd = elig.percentGeneralEducation() == null ? "-" : elig.percentGeneralEducation() + "%";

        sb.append("<div class=\"section-heading\">Eligibility and Placement</div>\n")
                .append("<table class=\"grid kv\">\n")
                .append("  <tr>")
                .append("<td class=\"label\">Primary Eligibility:</td>")
                .append("<td class=\"val\">").append(esc(elig.primaryEligibility())).append("</td>")
                .append("<td class=\"label\">Additional Eligibility:</td>")
                .append("<td class=\"val\">").append(esc(additional)).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Instructional Setting:</td>")
                .append("<td class=\"val\">").append(escOrDash(elig.instructionalSetting())).append("</td>")
                .append("<td class=\"label\">Time in General Ed:</td>")
                .append("<td class=\"val\">").append(esc(pctGenEd)).append("</td>")
                .append("</tr>\n")
                .append("  <tr>")
                .append("<td class=\"label\">Extended School Year:</td>")
                .append("<td class=\"val\">").append(elig.extendedSchoolYearRequired() ? "Required" : "Not Required").append("</td>")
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

    private static void appendPresentLevels(StringBuilder sb, String presentLevels) {
        if (presentLevels.isBlank()) {
            return;
        }
        sb.append("<div class=\"section-heading\">Present Levels of Academic Achievement and Functional Performance</div>\n")
                .append("<div class=\"goal-box\">").append(esc(presentLevels)).append("</div>\n");
    }

    private static void appendAnnualGoals(StringBuilder sb, IepPlanDocument doc) {
        if (doc.annualGoals().isEmpty()) {
            return;
        }
        sb.append("<div class=\"section-heading\">Measurable Annual Goals</div>\n");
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
            sb.append("</div>\n");
        }
    }

    private static void appendGoalField(StringBuilder sb, String label, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        sb.append("  <div class=\"goal-field\"><strong>").append(esc(label)).append(":</strong> ")
                .append(esc(value)).append("</div>\n");
    }

    private static void appendAccommodations(StringBuilder sb, IepPlanDocument doc) {
        sb.append("<div class=\"section-heading\">Accommodations and Modifications</div>\n");
        if (doc.accommodations().isEmpty()) {
            sb.append("<p>No classroom or testing accommodations recorded.</p>\n");
            return;
        }
        sb.append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th style=\"width:22%;\">Category</th>")
                .append("<th style=\"width:46%;\">Accommodation / Support</th>")
                .append("<th style=\"width:32%;\">Setting / Modification Notes</th>")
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
        sb.append("<div class=\"section-heading\">Programs and Related Services</div>\n")
                .append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th style=\"width:24%;\">Service</th>")
                .append("<th style=\"width:14%;\">Category</th>")
                .append("<th style=\"width:20%;\">Minutes / Frequency</th>")
                .append("<th style=\"width:20%;\">Service Dates</th>")
                .append("<th style=\"width:22%;\">Location / Provider</th>")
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
        sb.append("<div class=\"section-heading\">Team Participation and Signatures</div>\n")
                .append("<table class=\"grid\">\n")
                .append("  <thead><tr>")
                .append("<th style=\"width:32%;\">Participant Name</th>")
                .append("<th style=\"width:34%;\">Role</th>")
                .append("<th style=\"width:16%;\">Attendance</th>")
                .append("<th style=\"width:18%;\">Date Signed</th>")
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
