package org.hydrogen.domain.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import org.hydrogen.core.state.MichiganStateCompliancePack;
import org.hydrogen.db.lock.AppLockService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Guardians, emergency contacts and households are edited by staff, and every change to a student, their
 * enrollments, their guardians, their links, their contacts and their households is in the History.
 */
class GuardianHouseholdHistoryTest {

    private static final LocalDate ENTRY = LocalDate.of(2026, 9, 2);

    private static EnrollmentTestDb db;
    private static StudentService students;
    private static GuardianService guardians;
    private static HouseholdService households;
    private static RecordHistoryService history;

    @BeforeAll
    static void migrate() throws Exception {
        db = EnrollmentTestDb.create();
        AppLockService locks = new AppLockService();
        MichiganStateCompliancePack pack = new MichiganStateCompliancePack();
        EnrollmentService enrollments = new EnrollmentService(pack, locks);
        students = new StudentService(pack, locks, enrollments);
        guardians = new GuardianService();
        households = new HouseholdService();
        history = new RecordHistoryService();
    }

    @AfterAll
    static void close() {
        db.close();
    }

    // ---- guardians -------------------------------------------------------------------------------------------

    @Test
    void addingAGuardianCreatesThePersonAndTheLinkAndShowsInTheStudentsHistory() {
        long student = student("Gina", "Link");

        ServiceResult<Long> added = guardians.add(db.ds, db.staffUser, student,
                GuardianInput.builder("Rosa", "Link").email("rosa@example.test").mobile("734-555-0100").build(),
                new LinkInput("Mother", true, true, 1));

        assertThat(added.problems()).isEmpty();
        List<GuardianLink> links = guardians.links(db.ds, student);
        assertThat(links).hasSize(1);
        GuardianLink link = links.get(0);
        assertThat(link.displayName()).isEqualTo("Link, Rosa");
        assertThat(link.relationship()).isEqualTo("Mother");
        assertThat(link.educationalRights()).isTrue();
        assertThat(link.livesWith()).isTrue();
        assertThat(link.emergencyPriority()).isEqualTo(1);
        assertThat(link.phoneMobile()).isEqualTo("734-555-0100");
        assertThat(link.endedAt()).isNull();
        assertThat(link.id()).isEqualTo(added.value());

        List<String> lines = lines(student);
        assertThat(lines).anyMatch(l -> l.contains("Ms. Alvarez") && l.contains("Added") && l.contains("guardian"));
        assertThat(lines).anyMatch(l -> l.contains("Last name: Link") && l.contains("734-555-0100"));
        assertThat(lines).anyMatch(l -> l.contains("Relationship: Mother"));
    }

    @Test
    void aGuardianNeedsANameAndTheLinkNeedsARelationshipAndValidPriority() {
        long student = student("Val", "Idate");

        ServiceResult<Long> nameless = guardians.add(db.ds, db.staffUser, student,
                GuardianInput.builder(" ", "").build(), new LinkInput("Father", null, false, null));
        ServiceResult<Long> noRelationship = guardians.add(db.ds, db.staffUser, student,
                GuardianInput.builder("Al", "Idate").build(), new LinkInput(" ", null, false, null));
        ServiceResult<Long> badPriority = guardians.add(db.ds, db.staffUser, student,
                GuardianInput.builder("Al", "Idate").build(), new LinkInput("Father", null, false, 21));
        ServiceResult<Long> badPhoneKind = guardians.add(db.ds, db.staffUser, student,
                GuardianInput.builder("Al", "Idate").preferredPhoneKind("fax").build(), new LinkInput("Father", null, false, 1));

        assertThat(nameless.problems()).extracting(Problem::field).contains("lastName");
        assertThat(noRelationship.problems()).extracting(Problem::field).containsExactly("relationship");
        assertThat(badPriority.problems()).extracting(Problem::field).containsExactly("emergencyPriority");
        assertThat(badPhoneKind.problems()).extracting(Problem::field).containsExactly("preferredPhoneKind");
        assertThat(guardians.links(db.ds, student)).isEmpty();
        assertThat(db.count("SELECT COUNT(*) FROM dbo.guardians WHERE last_name = N'Idate'")).isZero();
    }

    @Test
    void aGuardiansPhoneChangeShowsInEverySiblingsHistoryAndTheFormSaysWhoElseIsLinked() {
        long maya = student("Maya", "Sibling");
        long jordan = student("Jordan", "Sibling");
        long outsider = student("Out", "Sider");
        long guardian = guardians.add(db.ds, db.staffUser, maya,
                GuardianInput.builder("Pat", "Sibling").mobile("734-555-0111").build(), new LinkInput("Father", true, true, 1)).value();
        long guardianId = guardians.links(db.ds, maya).get(0).guardianId();
        assertThat(guardians.linkExisting(db.ds, db.staffUser, jordan, guardianId, new LinkInput("Father", true, true, 1)).problems()).isEmpty();

        ServiceResult<Void> edited = guardians.update(db.ds, db.otherStaffUser, guardianId,
                GuardianInput.builder("Pat", "Sibling").mobile("734-555-0199").build());

        assertThat(edited.problems()).isEmpty();
        assertThat(guardians.linkedStudents(db.ds, guardianId)).extracting(LinkedStudent::firstName).containsExactlyInAnyOrder("Maya", "Jordan");
        for (long sibling : new long[] {maya, jordan}) {
            assertThat(lines(sibling)).anyMatch(l -> l.contains("Mr. Chen") && l.contains("734-555-0111") && l.contains("734-555-0199"));
        }
        assertThat(lines(outsider)).noneMatch(l -> l.contains("734-555-0199"));
        assertThat(guardian).isPositive();
    }

    @Test
    void endingALinkKeepsTheRowWithItsReasonAndLetsTheSamePersonBeLinkedAgain() {
        long student = student("End", "Link");
        long link = guardians.add(db.ds, db.staffUser, student, GuardianInput.builder("Una", "Link").build(), new LinkInput("Aunt", false, false, null)).value();
        long guardianId = guardians.links(db.ds, student).get(0).guardianId();

        assertThat(guardians.linkExisting(db.ds, db.staffUser, student, guardianId, new LinkInput("Aunt", false, false, null)).problems())
                .extracting(Problem::field).containsExactly("guardianId"); // already linked and active
        assertThat(guardians.endLink(db.ds, db.staffUser, link, " ").problems()).extracting(Problem::field).containsExactly("reason");
        assertThat(guardians.endLink(db.ds, db.staffUser, link, "Moved out of state").problems()).isEmpty();

        List<GuardianLink> all = guardians.links(db.ds, student);
        assertThat(all).hasSize(1);
        assertThat(all.get(0).endedAt()).isNotNull();
        assertThat(all.get(0).endedReason()).isEqualTo("Moved out of state");
        assertThat(db.count("SELECT COUNT(*) FROM dbo.student_guardians WHERE id = ?", link)).isEqualTo(1);
        assertThat(guardians.endLink(db.ds, db.staffUser, link, "Again").ok()).isFalse();
        assertThat(guardians.linkExisting(db.ds, db.staffUser, student, guardianId, new LinkInput("Aunt", false, false, null)).problems()).isEmpty();
        assertThat(lines(student)).anyMatch(l -> l.contains("Ended") && l.contains("Moved out of state"));
    }

    @Test
    void anOtherGuardianCanBeFoundByNamePhoneOrEmailIgnoringAccents() {
        long student = student("Find", "Me");
        guardians.add(db.ds, db.staffUser, student, GuardianInput.builder("Zoë", "Bränd").email("zoe@brand.test").mobile("313-555-0142").build(),
                new LinkInput("Mother", true, true, 1));

        assertThat(guardians.search(db.ds, "brand")).extracting(GuardianSummary::displayName).contains("Bränd, Zoë");
        assertThat(guardians.search(db.ds, "zoe@brand")).hasSize(1);
        assertThat(guardians.search(db.ds, "313-555-0142")).hasSize(1);
        assertThat(guardians.search(db.ds, "%")).isEmpty();
        assertThat(guardians.search(db.ds, " ")).isEmpty();
    }

    // ---- emergency contacts ----------------------------------------------------------------------------------

    @Test
    void emergencyContactsAreAddedEditedAndRemovedWithEveryStepInTheHistory() {
        long student = student("Emer", "Gency");

        ServiceResult<Long> added = guardians.addEmergencyContact(db.ds, db.staffUser, student,
                new EmergencyContactInput("Lou", "Neighbor", "Neighbor", "734-555-0123", null, 2, true, "Ring twice"));
        assertThat(added.problems()).isEmpty();
        assertThat(guardians.emergencyContacts(db.ds, student)).extracting(EmergencyContact::displayName).containsExactly("Neighbor, Lou");

        assertThat(guardians.updateEmergencyContact(db.ds, db.otherStaffUser, added.value(),
                new EmergencyContactInput("Lou", "Neighbor", "Neighbor", "734-555-0199", null, 1, true, "Ring twice")).problems()).isEmpty();
        assertThat(guardians.emergencyContacts(db.ds, student).get(0).phonePrimary()).isEqualTo("734-555-0199");

        assertThat(guardians.removeEmergencyContact(db.ds, db.staffUser, added.value()).problems()).isEmpty();
        assertThat(guardians.emergencyContacts(db.ds, student)).isEmpty();

        // The contact is gone but what it held and who removed it is still in the History.
        List<String> lines = lines(student);
        assertThat(lines).anyMatch(l -> l.contains("Added") && l.contains("emergency contact"));
        assertThat(lines).anyMatch(l -> l.contains("734-555-0123") && l.contains("734-555-0199"));
        assertThat(lines).anyMatch(l -> l.contains("Removed") && l.contains("emergency contact") && l.contains("Ms. Alvarez"));
    }

    @Test
    void anEmergencyContactNeedsANameAPhoneAndAValidPriority() {
        long student = student("Emer", "Invalid");

        assertThat(guardians.addEmergencyContact(db.ds, db.staffUser, student,
                new EmergencyContactInput("", "", null, "", null, 0, false, null)).problems())
                .extracting(Problem::field).contains("firstName", "lastName", "phonePrimary", "priority");
        assertThat(guardians.emergencyContacts(db.ds, student)).isEmpty();
    }

    // ---- households ------------------------------------------------------------------------------------------

    @Test
    void anAddressEditAppliesToEveryoneInTheHouseholdAndClearsTheResidencyCheck() {
        long maya = student("Home", "One");
        long jordan = student("Home", "Two");
        ServiceResult<Long> created = households.create(db.ds, db.staffUser, maya, new AddressInput("12 Elm St", null, "Canton", "MI", "48187"));
        assertThat(created.problems()).isEmpty();
        assertThat(households.addStudent(db.ds, db.staffUser, created.value(), jordan).problems()).isEmpty();
        db.jdbc().sql("UPDATE dbo.households SET residency_verified_on = '2026-09-01' WHERE id = ?").param(created.value()).update();

        ServiceResult<Void> moved = households.updateAddress(db.ds, db.otherStaffUser, created.value(),
                new AddressInput("98 Oak Ave", "Apt 2", "Plymouth", "MI", "48170"));

        assertThat(moved.problems()).isEmpty();
        Household household = households.forStudent(db.ds, jordan).get(0);
        assertThat(household.street1()).isEqualTo("98 Oak Ave");
        assertThat(household.city()).isEqualTo("Plymouth");
        assertThat(household.residencyVerifiedOn()).isNull();
        assertThat(household.members()).extracting(HouseholdMember::displayName).containsExactlyInAnyOrder("One, Home", "Two, Home");
        for (long member : new long[] {maya, jordan}) {
            assertThat(lines(member)).anyMatch(l -> l.contains("Mr. Chen") && l.contains("12 Elm St") && l.contains("98 Oak Ave"));
        }
    }

    @Test
    void aStudentWhoLivesSomewhereElseMovesToAnotherHouseholdAndTheMoveIsOnRecord() {
        long maya = student("Move", "One");
        long jordan = student("Move", "Two");
        long first = households.create(db.ds, db.staffUser, maya, new AddressInput("1 First St", null, "Canton", "MI", "48187")).value();
        households.addStudent(db.ds, db.staffUser, first, jordan);
        long second = households.create(db.ds, db.staffUser, student("Move", "Three"), new AddressInput("2 Second St", null, "Canton", "MI", "48187")).value();

        assertThat(households.moveStudent(db.ds, db.otherStaffUser, jordan, second).problems()).isEmpty();

        assertThat(households.forStudent(db.ds, jordan)).extracting(Household::id).containsExactly(second);
        assertThat(households.forStudent(db.ds, maya)).extracting(Household::id).containsExactly(first);
        assertThat(lines(jordan)).anyMatch(l -> l.contains("Mr. Chen") && l.contains("household"));
        assertThat(households.moveStudent(db.ds, db.staffUser, jordan, 987654L).ok()).isFalse();
    }

    @Test
    void anAddressNeedsAStreetAndItsPartsMustFitTheirColumns() {
        long student = student("Addr", "Ess");

        assertThat(households.create(db.ds, db.staffUser, student, new AddressInput(" ", null, null, null, null)).problems())
                .extracting(Problem::field).contains("street1");
        assertThat(households.create(db.ds, db.staffUser, student, new AddressInput("1 A St", null, "x".repeat(101), "MI", "48187")).problems())
                .extracting(Problem::field).contains("city");
        assertThat(households.create(db.ds, db.staffUser, student, new AddressInput("1 A St", null, "Canton", "Michigan", "48187")).problems())
                .extracting(Problem::field).contains("stateCode");
        assertThat(households.forStudent(db.ds, student)).isEmpty();
    }

    // ---- history ---------------------------------------------------------------------------------------------

    @Test
    void historyIsNewestFirstGroupsOneChangeIntoOneEventAndNamesWhoDidIt() {
        long id = student("Hist", "Ory");
        students.update(db.ds, db.otherStaffUser, id, StudentEdit.of(students.find(db.ds, id).orElseThrow()).middleName("Q").gender("M").build());

        HistoryPage page = history.history(db.ds, id, 50, null);

        assertThat(page.events()).isNotEmpty();
        HistoryEvent latest = page.events().get(0);
        assertThat(latest.actorName()).isEqualTo("Mr. Chen");
        assertThat(latest.subject()).isEqualTo("student");
        assertThat(latest.operation()).isEqualTo("UPDATE");
        assertThat(latest.fields()).extracting(FieldChange::label).containsExactlyInAnyOrder("Middle name", "Gender");
        assertThat(latest.summary()).contains("Mr. Chen").contains("Middle name");
        // The creation is further down, by the registrar, and the list is in time order, newest first.
        assertThat(page.events()).extracting(HistoryEvent::actorName).contains("Ms. Alvarez");
        assertThat(page.events()).extracting(HistoryEvent::changedAt).isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    void historyPagesWithoutSplittingAChangeAcrossTwoPages() {
        long id = student("Page", "Turner");
        for (int i = 0; i < 5; i++) {
            students.update(db.ds, db.staffUser, id,
                    StudentEdit.of(students.find(db.ds, id).orElseThrow()).middleName("M" + i).gender(i % 2 == 0 ? "F" : "M").build());
        }
        int total = history.history(db.ds, id, 500, null).events().size();

        HistoryPage first = history.history(db.ds, id, 5, null);
        assertThat(first.hasMore()).isTrue();
        assertThat(first.events()).isNotEmpty();
        List<HistoryEvent> collected = new java.util.ArrayList<>(first.events());
        HistoryPage next = first;
        int guard = 0;
        while (next.hasMore() && guard++ < 50) {
            next = history.history(db.ds, id, 5, next.nextBefore());
            collected.addAll(next.events());
        }
        // Every event arrives exactly once, whole.
        assertThat(collected).hasSize(total);
        assertThat(collected).extracting(HistoryEvent::key).doesNotHaveDuplicates();
    }

    @Test
    void oneStudentsHistoryNeverContainsAnotherStudentsRows() {
        long a = student("Own", "Ed");
        long b = student("Not", "Mine");
        guardians.add(db.ds, db.staffUser, b, GuardianInput.builder("Secret", "Guardian").mobile("999-555-0000").build(), new LinkInput("Mother", true, true, 1));

        assertThat(lines(a)).noneMatch(l -> l.contains("Secret") || l.contains("999-555-0000") || l.contains("Mine"));
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    private static long student(String first, String last) {
        return students.create(db.ds, db.staffUser,
                NewStudent.builder(first, last, LocalDate.of(2011, 1, 1)).school(db.schoolA).grade("08").entry(ENTRY).build(), true).studentId();
    }

    private static List<String> lines(long studentId) {
        return history.history(db.ds, studentId, 500, null).events().stream().map(e -> e.summary() + " " + e.detail()).toList();
    }
}
