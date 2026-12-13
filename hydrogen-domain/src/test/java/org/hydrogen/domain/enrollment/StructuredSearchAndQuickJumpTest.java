package org.hydrogen.domain.enrollment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import org.hydrogen.core.state.MichiganStateCompliancePack;
import org.hydrogen.db.lock.AppLockService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Free-text and structured student search ({@code grade=10;status=active;school=...;role=home}) and the
 * server-side Quick Jump with its table of older screen names.
 */
class StructuredSearchAndQuickJumpTest {

    private static final LocalDate ENTRY = LocalDate.of(2026, 9, 2);
    /** Words that must never be shown to a user, whatever they typed to get there. */
    private static final List<String> BANNED_WORDS = List.of(
            "PowerSchool", "MISTAR", "Skyward", "Infinite Campus", "Synergy", "Aeries");

    private static EnrollmentTestDb db;
    private static StudentSearchService search;
    private static QuickJumpService quickJump;
    private static long jose;
    private static long maya;
    private static long noor;
    private static long wendy;
    private static long split;

    @BeforeAll
    static void seed() throws Exception {
        db = EnrollmentTestDb.create();
        AppLockService locks = new AppLockService();
        MichiganStateCompliancePack pack = new MichiganStateCompliancePack();
        EnrollmentService enrollments = new EnrollmentService(pack, locks);
        StudentService students = new StudentService(pack, locks, enrollments);
        search = new StudentSearchService();
        quickJump = new QuickJumpService(search);

        jose = create(students, "José", "García", "10", db.schoolA, "9940281741", "LOCAL-1010");
        maya = create(students, "Maya", "Quillfeather", "11", db.schoolB, null, null);
        noor = create(students, "Noor", "Plainwell", "09", db.schoolA, null, null);
        wendy = create(students, "Wendy", "Gone", "10", db.schoolA, null, null);
        long wendyEnrollment = db.count("SELECT id FROM dbo.enrollments WHERE student_id = ?", wendy);
        enrollments.withdraw(db.ds, db.staffUser, wendyEnrollment, new WithdrawRequest(LocalDate.of(2026, 10, 1), "08"));
        split = db.bareStudent("SPLIT-9", "Shared", "Timer");
        enrollments.enroll(db.ds, db.staffUser, split, EnrollmentRequest.at(db.schoolA, "12", ENTRY).fte("0.50").build());
        enrollments.enroll(db.ds, db.staffUser, split,
                EnrollmentRequest.at(db.schoolB, "12", ENTRY).fte("0.50").role("center_program").build());
    }

    @AfterAll
    static void close() {
        db.close();
    }

    // ---- the parser ----------------------------------------------------------------------------------------

    @Test
    void theParserSplitsOnSpacesAndSemicolonsAndAcceptsEqualsOrColon() {
        SearchQuery query = SearchQuery.parse("grade=10; school:canton  role=home status:all maya smith");

        assertThat(query.grades()).containsExactly("10");
        assertThat(query.schools()).containsExactly("canton");
        assertThat(query.roles()).containsExactly("home");
        assertThat(query.status()).isEqualTo(SearchQuery.Status.ALL);
        assertThat(query.words()).containsExactly("maya", "smith");
        assertThat(query.ignored()).isEmpty();
    }

    @Test
    void gradesTakeASingleValueARangeOrAList() {
        assertThat(SearchQuery.parse("grade=10").grades()).containsExactly("10");
        assertThat(SearchQuery.parse("gr:9,10").grades()).containsExactly("9", "10");
        assertThat(SearchQuery.parse("grade:9-12").grades()).containsExactly("9", "10", "11", "12");
        assertThat(SearchQuery.parse("grade=K,1").grades()).containsExactly("K", "1");
    }

    @Test
    void aPlainSearchIsJustWordsAndAnUnknownKeyIsReportedNotSilentlyDropped() {
        assertThat(SearchQuery.parse("Garcia, José").words()).containsExactly("Garcia", "José");
        assertThat(SearchQuery.parse("").isEmpty()).isTrue();
        SearchQuery unknown = SearchQuery.parse("ell=yes grade=10");
        assertThat(unknown.ignored()).containsExactly("ell=yes");
        assertThat(unknown.grades()).containsExactly("10");
        assertThat(SearchQuery.parse("status=bogus").ignored()).containsExactly("status=bogus");
        assertThat(SearchQuery.parse("role=homeroom").ignored()).containsExactly("role=homeroom");
    }

    @Test
    void anAbsurdlyLongSearchIsCutDownSoItCannotOverflowTheDatabasesParameterLimit() {
        String huge = "grade=0-99 ".repeat(40) + "word ".repeat(500) + "school=a ".repeat(500);

        SearchQuery query = SearchQuery.parse(huge);

        assertThat(query.text()).hasSize(SearchQuery.MAX_TEXT);
        assertThat(query.words().size()).isLessThanOrEqualTo(10);
        assertThat(query.grades().size()).isLessThanOrEqualTo(30);
        assertThat(search.search(db.ds, query, 5, 0).total()).isGreaterThanOrEqualTo(0); // runs, does not throw
    }

    @Test
    void theParserKeepsTheOriginalTextSoPrevAndNextCanCarryIt() {
        assertThat(SearchQuery.parse("grade=10;school=canton").text()).isEqualTo("grade=10;school=canton");
    }

    // ---- free text -----------------------------------------------------------------------------------------

    @Test
    void namesMatchIgnoringCaseAndAccentsInAnyOrder() {
        assertThat(ids("garcia")).containsExactly(jose);
        assertThat(ids("JOSE")).containsExactly(jose);
        assertThat(ids("garcía josé")).containsExactly(jose);
        assertThat(ids("Garcia, Jose")).containsExactly(jose);
        assertThat(ids("quill")).containsExactly(maya);
        assertThat(ids("zzz-nobody")).isEmpty();
    }

    @Test
    void aStudentNumberOrAStateStudentIdMatchesByPrefix() {
        String sisId = db.text("SELECT sis_id FROM dbo.students WHERE id = ?", maya);
        assertThat(ids(sisId)).containsExactly(maya);
        assertThat(ids("LOCAL-10")).containsExactly(jose);
        assertThat(ids("994028")).containsExactly(jose);
        assertThat(ids("id=LOCAL-1010")).containsExactly(jose);
        assertThat(ids("uic=9940281741")).containsExactly(jose);
    }

    @Test
    void wildcardCharactersInTheSearchAreLiteralText() {
        assertThat(ids("%")).isEmpty();
        assertThat(ids("_")).isEmpty();
        assertThat(ids("[a-z]")).isEmpty();
    }

    // ---- structured filters --------------------------------------------------------------------------------

    @Test
    void gradeFiltersUseTheOpenEnrollmentAndOnlyActiveStudentsAreListedByDefault() {
        assertThat(ids("grade=10")).containsExactly(jose);
        assertThat(ids("grade:9-11")).containsExactlyInAnyOrder(jose, maya, noor);
        assertThat(ids("gr:9,12")).containsExactlyInAnyOrder(noor, split);
        assertThat(ids("grade=9")).containsExactly(noor); // "9" finds the grade stored as 09
    }

    @Test
    void statusWidensTheListToWithdrawnStudents() {
        assertThat(ids("Gone")).isEmpty();
        assertThat(ids("Gone status=withdrawn")).containsExactly(wendy);
        assertThat(ids("Gone status=all")).containsExactly(wendy);
        assertThat(ids("grade=10 status=all")).containsExactlyInAnyOrder(jose, wendy);
        assertThat(ids("grade=10 status=active")).containsExactly(jose);
    }

    @Test
    void schoolMatchesPartOfTheNameOrTheId() {
        assertThat(ids("school=canton grade=10")).containsExactly(jose);
        assertThat(ids("school:ford")).containsExactlyInAnyOrder(maya, split);
        assertThat(ids("school=" + db.schoolB + " maya")).containsExactly(maya);
        assertThat(ids("school=nowhere")).isEmpty();
    }

    @Test
    void roleFindsStudentsWithThatKindOfOpenEnrollment() {
        assertThat(ids("role=center_program")).containsExactly(split);
        assertThat(ids("role=home grade=12")).containsExactly(split);
    }

    @Test
    void filtersAndWordsCombineWithAnd() {
        assertThat(ids("school=canton grade=10 garcia")).containsExactly(jose);
        assertThat(ids("school=ford grade=10 garcia")).isEmpty();
    }

    @Test
    void resultsAreOrderedByLastNameAndPagedWithATotal() {
        SearchPage all = search.search(db.ds, SearchQuery.parse("status=all school=canton"), 2, 0);
        SearchPage rest = search.search(db.ds, SearchQuery.parse("status=all school=canton"), 2, 2);

        assertThat(all.total()).isGreaterThanOrEqualTo(4);
        assertThat(all.rows()).hasSize(2);
        assertThat(all.rows()).extracting(StudentSummary::lastName).isSortedAccordingTo(String.CASE_INSENSITIVE_ORDER);
        assertThat(rest.rows()).extracting(StudentSummary::id).doesNotContainAnyElementsOf(
                all.rows().stream().map(StudentSummary::id).toList());
        StudentSummary row = search.search(db.ds, SearchQuery.parse("garcia"), 10, 0).rows().get(0);
        assertThat(row.displayName()).isEqualTo("García, José");
        assertThat(row.schoolName()).isEqualTo("Canton High");
        assertThat(row.gradeLevel()).isEqualTo("10");
    }

    @Test
    void neighboursStepThroughTheSameSearchSoTheNextStudentIsTheNextResult() {
        SearchQuery query = SearchQuery.parse("grade=9-11");
        List<Long> order = search.search(db.ds, query, 50, 0).rows().stream().map(StudentSummary::id).toList();
        assertThat(order).hasSize(3);

        Neighbors middle = search.neighbors(db.ds, query, order.get(1));
        Neighbors first = search.neighbors(db.ds, query, order.get(0));
        Neighbors last = search.neighbors(db.ds, query, order.get(2));

        assertThat(middle.position()).isEqualTo(2);
        assertThat(middle.total()).isEqualTo(3);
        assertThat(middle.previousId()).isEqualTo(order.get(0));
        assertThat(middle.nextId()).isEqualTo(order.get(2));
        assertThat(first.previousId()).isNull();
        assertThat(last.nextId()).isNull();
        // A student outside the search has no place in it.
        assertThat(search.neighbors(db.ds, query, wendy).position()).isZero();
    }

    // ---- Quick Jump ----------------------------------------------------------------------------------------

    @Test
    void anOlderScreenNameJumpsToTheSameScreenAsTheNewOne() {
        assertThat(quickJump.jump(db.ds, "Students").target()).isEqualTo("/students");
        assertThat(quickJump.jump(db.ds, "quick lookup").target()).isEqualTo("/students");
        assertThat(quickJump.jump(db.ds, "STU").target()).isEqualTo("/students");
        assertThat(quickJump.jump(db.ds, "  Quick Admit ").target()).isEqualTo("/students/new");
        assertThat(quickJump.jump(db.ds, "new student").target()).isEqualTo("/students/new");
    }

    @Test
    void theResultNamesTheScreenByItsOwnTitleNeverByTheOlderName() {
        QuickJumpResult result = quickJump.jump(db.ds, "quick admit");

        assertThat(result.screens()).extracting(ScreenMatch::title).containsExactly("New student");
        assertThat(result.screens().toString().toLowerCase(Locale.ROOT)).doesNotContain("quick admit");
    }

    @Test
    void aStudentNumberJumpsStraightToThatStudentsRecord() {
        String sisId = db.text("SELECT sis_id FROM dbo.students WHERE id = ?", maya);

        assertThat(quickJump.jump(db.ds, sisId).target()).isEqualTo("/students/" + maya + "/record");
        assertThat(quickJump.jump(db.ds, "LOCAL-1010").target()).isEqualTo("/students/" + jose + "/record");
        assertThat(quickJump.jump(db.ds, "9940281741").target()).isEqualTo("/students/" + jose + "/record");
    }

    @Test
    void oneMatchingNameJumpsAndSeveralOrNoneLeaveTheChoiceToTheUser() {
        assertThat(quickJump.jump(db.ds, "quillfeather").target()).isEqualTo("/students/" + maya + "/record");

        QuickJumpResult several = quickJump.jump(db.ds, "grade=9-12");
        assertThat(several.target()).isNull();
        assertThat(several.students()).hasSizeBetween(2, QuickJumpService.MAX_STUDENTS);
        assertThat(several.listPath()).isEqualTo("/students?q=grade%3D9-12");

        QuickJumpResult none = quickJump.jump(db.ds, "zzz-nobody");
        assertThat(none.target()).isNull();
        assertThat(none.students()).isEmpty();
        assertThat(none.listPath()).isEqualTo("/students?q=zzz-nobody");
    }

    @Test
    void aBlankQuickJumpGoesToTheStudentList() {
        assertThat(quickJump.jump(db.ds, "   ").target()).isNull();
        assertThat(quickJump.jump(db.ds, null).listPath()).isEqualTo("/students");
    }

    @Test
    void screensNamedInOlderVocabularyThatDoNotExistHereAreNotInventedAndNoVendorNameIsEverShown() {
        // "Gradesheet" is not a screen in this build, so it is a student search that finds nobody.
        QuickJumpResult gradesheet = quickJump.jump(db.ds, "gradesheet");
        assertThat(gradesheet.target()).isNull();
        assertThat(gradesheet.screens()).isEmpty();

        for (String text : QuickJumpService.screenTitles()) {
            assertThat(text).doesNotContainIgnoringCase("quick lookup");
            for (String banned : BANNED_WORDS) {
                assertThat(text).doesNotContainIgnoringCase(banned);
            }
        }
    }

    @Test
    void theOlderVocabularyLivesOnlyInTheServerSideTable() {
        assertThat(QuickJumpService.aliasCount()).isGreaterThanOrEqualTo(6);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private static List<Long> ids(String query) {
        return search.search(db.ds, SearchQuery.parse(query), 50, 0).rows().stream().map(StudentSummary::id).toList();
    }

    private static long create(StudentService students, String first, String last, String grade, long school,
            String stateId, String sisId) {
        NewStudent.Builder student = NewStudent.builder(first, last, LocalDate.of(2011, 1, 1)).school(school).grade(grade).entry(ENTRY);
        if (stateId != null) {
            student.stateStudentId(stateId);
        }
        if (sisId != null) {
            student.sisId(sisId);
        }
        return students.create(db.ds, db.staffUser, student.build(), true).studentId();
    }
}
