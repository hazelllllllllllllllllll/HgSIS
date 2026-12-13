package org.hydrogen.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import org.hydrogen.spi.RosterImportProvider;
import org.hydrogen.spi.RosterImportProvider.RosterRecord;
import org.hydrogen.spi.SpiVersion;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OneRosterCsvProviderTest {

    private static final String BOM = "﻿";

    @TempDir
    Path tmp;

    @Test
    void discoveredThroughServiceLoader() {
        List<RosterImportProvider> providers = ServiceLoader.load(RosterImportProvider.class).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        assertThat(providers).extracting(RosterImportProvider::providerId).contains("oneroster-csv");
        RosterImportProvider p = providers.stream()
                .filter(x -> x.providerId().equals("oneroster-csv"))
                .findFirst()
                .orElseThrow();
        assertThat(p).isInstanceOf(OneRosterCsvProvider.class);
        assertThat(p.spiVersion()).isEqualTo(SpiVersion.CURRENT);
    }

    @Test
    void readsOneRoster11DirectoryWithBomQuotedCommasAndTobedeletedFiltering() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("or11"));
        write(dir, "orgs.csv", BOM + "sourcedId,status,dateLastModified,name,type,identifier,parentSourcedId\r\n"
                + "d1,active,2026-08-01,Lakeview Public Schools,district,82000,\r\n"
                + "sch1,,2026-08-01,\"Lakeview High School, East Campus\",school,01234,d1\r\n"
                + "sch2,active,2026-08-01,Lakeview Middle,school,05678,d1\r\n"
                + "sch3,ToBeDeleted,2026-08-01,Closed Elementary,school,09999,d1\r\n");
        write(dir, "users.csv", BOM + "sourcedId,status,dateLastModified,enabledUser,orgSourcedIds,role,username,"
                + "userIds,givenName,familyName,middleName,identifier,email,sms,phone,agentSourcedIds,grades,password\r\n"
                + "u1,active,2026-08-01,true,sch1,student,jdoe,,Jane,\"Doe, Jr.\",,S-1001,,,,u3,09,\r\n"
                + "u2,active,2026-08-01,true,sch1,teacher,tsmith,,Tom,Smith,,T-1,tsmith@example.org,,,,,\r\n"
                + "u3,active,2026-08-01,true,sch1,parent,pdoe,,Pat,Doe,,,,,,u1,,\r\n"
                + "u4,tobedeleted,2026-08-01,true,sch1,student,gone,,Gone,Student,,S-9,,,,,10,\r\n");
        write(dir, "courses.csv", "sourcedId,status,dateLastModified,schoolYearSourcedId,title,courseCode,grades,orgSourcedId,subjects\n"
                + "c1,active,2026-08-01,y2027,\"Algebra I, Honors\",MATH101,09,sch1,math\n"
                + "c2,tobedeleted,2026-08-01,y2027,Old Course,OLD1,,sch1,\n");
        write(dir, "classes.csv", "sourcedId,status,dateLastModified,title,grades,courseSourcedId,classCode,classType,location,schoolSourcedId,termSourcedIds,subjects\n"
                + "k1,active,2026-08-01,Algebra I - P1,09,c1,MATH101-1,scheduled,Rm 12,sch1,t1,math\n"
                + "k2,tobedeleted,2026-08-01,Dropped,09,c1,MATH101-2,scheduled,,sch1,t1,\n");
        write(dir, "enrollments.csv", "sourcedId,status,dateLastModified,classSourcedId,schoolSourcedId,userSourcedId,role,primary,beginDate,endDate\n"
                + "e1,active,2026-08-01,k1,sch1,u1,student,false,2026-08-25,\n"
                + "e2,active,2026-08-01,k1,sch1,u2,teacher,true,2026-08-25,\n"
                + "e3,TOBEDELETED,2026-08-01,k1,sch1,u1,student,false,,\n"
                + "e4,active,2026-08-01,k1,sch1,u4,student,false,,\n"
                + "e5,active,2026-08-01,k2,sch1,u1,student,false,,\n");
        write(dir, "demographics.csv", "sourcedId,status,dateLastModified,birthDate,sex\n"
                + "u1,active,2026-08-01,2011-03-04,female\n");

        List<RosterRecord> records = fetch("or11");

        assertThat(kinds(records, "school")).extracting(r -> r.fields().get("sourcedId")).containsExactly("sch1", "sch2");
        assertThat(kinds(records, "school").getFirst().fields())
                .containsEntry("name", "Lakeview High School, East Campus")
                .containsEntry("identifier", "01234")
                .containsEntry("sourceFile", "orgs.csv")
                .containsEntry("sourceLine", "3")
                .containsEntry("sourceProvider", "oneroster-csv");

        RosterRecord student = only(records, "student");
        assertThat(student.fields())
                .containsEntry("sourcedId", "u1")
                .containsEntry("familyName", "Doe, Jr.")
                .containsEntry("identifier", "S-1001")
                .containsEntry("birthDate", "2011-03-04")
                .containsEntry("sex", "female")
                .containsEntry("role", "student")
                .doesNotContainKey("password");
        assertThat(only(records, "staff").fields()).containsEntry("sourcedId", "u2").containsEntry("email", "tsmith@example.org");
        assertThat(only(records, "guardian").fields()).containsEntry("agentSourcedIds", "u1");

        assertThat(only(records, "course").fields()).containsEntry("title", "Algebra I, Honors");
        assertThat(only(records, "section").fields()).containsEntry("sourcedId", "k1").containsEntry("courseSourcedId", "c1");
        // e3 tobedeleted; e4 points at a deleted user; e5 at a deleted class.
        assertThat(kinds(records, "enrollment")).extracting(r -> r.fields().get("sourcedId")).containsExactly("e1", "e2");

        assertThat(records).noneMatch(r -> r.fields().containsValue("u4") && !r.kind().equals("enrollment"));
        assertThat(records).allSatisfy(r -> assertThat(r.fields()).containsKey("sourcedId"));
    }

    @Test
    void readsOneRoster12DirectoryWithRolesFileAndMissingOptionalFiles() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("or12"));
        write(dir, "users.csv", "sourcedId,status,dateLastModified,enabledUser,username,userIds,givenName,familyName,"
                + "middleName,identifier,email,sms,phone,agentSourcedIds,grades,password,userMasterIdentifier,"
                + "resourceSourcedIds,preferredGivenName,preferredMiddleName,preferredFamilyName,primaryOrgSourcedId,pronouns\n"
                + "u10,active,2026-08-01,true,amy,,Amy,Lee,,S-10,,,,,10,,1234567890,,Ames,,,sch9,she/her\n"
                + "u11,active,2026-08-01,true,bob,,Bob,Ng,,T-11,,,,,,,,,,,,sch9,\n");
        write(dir, "roles.csv", "sourcedId,status,dateLastModified,userSourcedId,roleType,role,beginDate,endDate,orgSourcedId,userProfileSourcedId\n"
                + "r1,active,2026-08-01,u10,secondary,aide,,,sch9,\n"
                + "r2,active,2026-08-01,u10,primary,student,,,sch9,\n"
                + "r3,active,2026-08-01,u11,primary,teacher,,,sch9,\n");

        List<RosterRecord> records = fetch("or12");

        assertThat(only(records, "student").fields())
                .containsEntry("sourcedId", "u10")
                .containsEntry("userMasterIdentifier", "1234567890")
                .containsEntry("preferredGivenName", "Ames")
                .containsEntry("primaryOrgSourcedId", "sch9");
        assertThat(only(records, "staff").fields()).containsEntry("sourcedId", "u11").containsEntry("role", "teacher");
        assertThat(kinds(records, "school")).isEmpty();
        assertThat(kinds(records, "enrollment")).isEmpty();
    }

    @Test
    void refusesPathTraversalAndMissingDirectories() throws IOException {
        OneRosterCsvProvider p = new OneRosterCsvProvider();
        Path base = Files.createDirectory(tmp.resolve("base"));
        Path inside = Files.createDirectory(base.resolve("district42"));
        write(inside, "orgs.csv", "sourcedId,status,name,type\nsch1,active,A,school\n");
        Path outside = Files.createDirectory(tmp.resolve("secret"));
        write(outside, "orgs.csv", "sourcedId,status,name,type\nx,active,X,school\n");
        String b = base.toString();

        assertThatThrownBy(() -> p.fetch(Map.of("dir", "district42/../../secret", "baseDir", b)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("..");
        assertThatThrownBy(() -> p.fetch(Map.of("dir", "..\\secret", "baseDir", b)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("..");
        // I-6: an absolute dir is refused outright, even one that names a real directory.
        assertThatThrownBy(() -> p.fetch(Map.of("dir", outside.toString(), "baseDir", b)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("relative");
        assertThatThrownBy(() -> p.fetch(Map.of("baseDir", b))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'dir' setting is required");
        assertThatThrownBy(() -> p.fetch(Map.of("dir", "nope", "baseDir", b)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a directory");
        Files.createDirectory(base.resolve("empty"));
        assertThatThrownBy(() -> p.fetch(Map.of("dir", "empty", "baseDir", b)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no OneRoster CSV files");

        try {
            Files.createSymbolicLink(base.resolve("escape"), outside);
            assertThatThrownBy(() -> p.fetch(Map.of("dir", "escape", "baseDir", b)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("outside");
        } catch (UnsupportedOperationException | IOException ignored) {
            // Symlinks need extra rights on some Windows hosts; the '..' checks above still apply.
        }

        assertThat(p.fetch(Map.of("dir", "district42", "baseDir", b)).records())
                .extracting(RosterRecord::kind)
                .containsExactly("school");
    }

    // I-7: without baseDir any directory the service account can read was reachable.
    @Test
    void refusesToRunWithoutBaseDir() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "orgs.csv", "sourcedId,status,name,type\nsch1,active,A,school\n");
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", dir.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'baseDir' setting is required");
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "d", "baseDir", " ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'baseDir' setting is required");
    }

    // I-6: absolute, UNC and drive-letter inputs are refused lexically, before any filesystem call. On Windows
    // Server, touching \\host\share would send the service account's NTLM hash to that host. The baseDir here
    // does not exist, so reaching the filesystem would give "could not be resolved" instead.
    @Test
    void absoluteUncAndDriveLetterDirsAreRefusedBeforeTouchingTheFilesystem() {
        String missingBase = tmp.resolve("does-not-exist").toString();
        for (String raw : List.of("\\\\attacker\\share", "\\\\?\\UNC\\attacker\\share", "//attacker/share",
                "/etc", "C:\\Windows", "c:relative", "\\rooted", tmp.toAbsolutePath().toString())) {
            assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", raw, "baseDir", missingBase)))
                    .as(raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("'dir' must be a path relative to 'baseDir'");
        }
    }

    // C-2: dir itself is contained, but each file inside it was opened following symlinks.
    @Test
    void symlinkedCsvFileIsRefusedWithoutReadingIt() throws IOException {
        Path base = Files.createDirectory(tmp.resolve("base"));
        Path inside = Files.createDirectory(base.resolve("inside"));
        write(inside, "orgs.csv", "sourcedId,status,name,type\nsch1,active,A,school\n");
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        write(outside, "users.csv",
                "sourcedId,status,role,givenName,familyName\nu9,active,student,Zelphinia,Quartermaine\n");
        try {
            Files.createSymbolicLink(inside.resolve("users.csv"), Path.of("..", "..", "outside", "users.csv"));
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            Assumptions.abort("this host cannot create symbolic links: " + e.getClass().getSimpleName());
        }
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "inside", "baseDir", base.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("users.csv")
                .hasMessageContaining("symbolic link")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Zelphinia").doesNotContain("Quartermaine")
                        .doesNotContain("outside"));

        // A symlink to a file in the same directory is refused too: links are never followed.
        Files.delete(inside.resolve("users.csv"));
        write(inside, "real.csv", "sourcedId,status,role,givenName,familyName\n");
        Files.createSymbolicLink(inside.resolve("users.csv"), Path.of("real.csv"));
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "inside", "baseDir", base.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("symbolic link");
    }

    @Test
    void csvNameThatIsADirectoryIsRefused() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "orgs.csv", "sourcedId,status,name,type\nsch1,active,A,school\n");
        Files.createDirectory(dir.resolve("users.csv"));
        assertThatThrownBy(() -> fetch("d"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("users.csv is not a regular file");
    }

    // Re-review N-4: blank ids got past the integrity checks.
    @Test
    void blankIdsAreRefusedInEveryFile() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "orgs.csv", "sourcedId,status,name,type\n,active,Blank,school\nsch1,active,A,school\n");
        write(dir, "courses.csv", "sourcedId,status,title\n,active,T\n");
        write(dir, "users.csv", "sourcedId,status,role,givenName\n,active,student,Zelphinia\nU1,active,student,Y\n");
        write(dir, "roles.csv", "sourcedId,status,userSourcedId,roleType,role\n,active,U1,primary,student\n"
                + "r2,active,,primary,student\n");
        write(dir, "demographics.csv", "sourcedId,status,birthDate\n,active,2010-01-01\n");
        write(dir, "classes.csv", "sourcedId,status,title\n,active,Blank\nC1,active,Math\n");
        write(dir, "enrollments.csv", "sourcedId,status,classSourcedId,userSourcedId,role\n"
                + "E1,active,,,student\n"
                + "E2,active,C1,,student\n"
                + "E3,active,,U1,student\n"
                + ",active,C1,U1,student\n");
        assertThatThrownBy(() -> fetch("d"))
                .isInstanceOf(CutoverRefusedException.class)
                .satisfies(e -> assertThat(((CutoverRefusedException) e).code()).isEqualTo("ROSTER_INTEGRITY"))
                .hasMessageContaining("orgs.csv line 2 MISSING_ID")
                .hasMessageContaining("courses.csv line 2 MISSING_ID")
                .hasMessageContaining("classes.csv line 2 MISSING_ID")
                .hasMessageContaining("roles.csv line 2 MISSING_ID")
                .hasMessageContaining("roles.csv line 3 MISSING_ID")
                .hasMessageContaining("demographics.csv line 2 MISSING_ID")
                .hasMessageContaining("users.csv line 2 MISSING_ID")
                .hasMessageContaining("enrollments.csv line 2 MISSING_ID")
                .hasMessageContaining("enrollments.csv line 3 MISSING_ID")
                .hasMessageContaining("enrollments.csv line 4 MISSING_ID")
                .hasMessageContaining("enrollments.csv line 5 MISSING_ID")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("DANGLING").doesNotContain("Zelphinia"));
    }

    // Re-review: a hard link can point outside baseDir without being a symlink.
    @Test
    void hardLinkedCsvFileIsRefusedWhereTheFilesystemReportsLinkCounts() throws IOException {
        Path base = Files.createDirectory(tmp.resolve("base"));
        Path inside = Files.createDirectory(base.resolve("inside"));
        Path outside = Files.createDirectory(tmp.resolve("outside"));
        write(outside, "users.csv", "sourcedId,status,role,givenName\nu9,active,student,Zelphinia\n");
        try {
            Files.createLink(inside.resolve("users.csv"), outside.resolve("users.csv"));
            Files.getAttribute(inside.resolve("users.csv"), "unix:nlink");
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException | SecurityException e) {
            Assumptions.abort("this filesystem cannot create or count hard links: " + e.getClass().getSimpleName());
        }
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "inside", "baseDir", base.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("oneroster-csv: users.csv has more than one hard link; refused")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Zelphinia"));
    }

    // M-3: maxRows may lower the built-in cap but never raise it.
    @Test
    void maxRowsMayOnlyLowerTheBuiltInCap() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "orgs.csv", "sourcedId,status,name,type\nsch1,active,A,school\nsch2,active,B,school\n");
        String b = tmp.toString();
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "d", "baseDir", b,
                        "maxRows", Long.toString(CsvReader.Limits.DEFAULT.maxRows() + 1))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("may only lower");
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "d", "baseDir", b, "maxRows", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", "d", "baseDir", b, "maxRows", "1")))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("row limit of 1");
        assertThat(new OneRosterCsvProvider().fetch(Map.of("dir", "d", "baseDir", b, "maxRows", "2")).records())
                .hasSize(2);
    }

    // M-4: users with an unknown or blank role were dropped silently while their enrollments were still emitted.
    @Test
    void unknownRoleUsersAndDanglingEnrollmentsAreRefusedByLine() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "users.csv", "sourcedId,status,role,givenName,familyName\n"
                + "u1,active,student,Jane,Doe\n"
                + "u2,active,wizard-of-Zelphinia,Zelphinia,Quartermaine\n"
                + "u3,active,,Blank,Role\n");
        write(dir, "classes.csv", "sourcedId,status,title\nk1,active,Algebra\n");
        write(dir, "enrollments.csv", "sourcedId,status,classSourcedId,userSourcedId,role\n"
                + "e1,active,k1,u1,student\n"
                + "e2,active,k1,u2,student\n"
                + "e3,active,k404,u1,student\n"
                + "e4,active,k1,u404,student\n");
        assertThatThrownBy(() -> fetch("d"))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessageContaining("users.csv line 3 UNKNOWN_ROLE")
                .hasMessageContaining("users.csv line 4 UNKNOWN_ROLE")
                .hasMessageContaining("enrollments.csv line 3 DANGLING_USER")
                .hasMessageContaining("enrollments.csv line 4 DANGLING_CLASS")
                .hasMessageContaining("enrollments.csv line 5 DANGLING_USER")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("wizard").doesNotContain("Zelphinia")
                        .doesNotContain("u404").doesNotContain("k404"))
                .satisfies(e -> assertThat(((CutoverRefusedException) e).code()).isEqualTo("ROSTER_INTEGRITY"));
    }

    @Test
    void enrollmentsWithoutUsersOrClassesFilesAreRefused() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "enrollments.csv", "sourcedId,status,classSourcedId,userSourcedId,role\ne1,active,k1,u1,student\n");
        assertThatThrownBy(() -> fetch("d"))
                .isInstanceOf(CutoverRefusedException.class)
                .hasMessageContaining("enrollments.csv line 2 DANGLING_USER");
    }

    // I-5: one character budget covers every file of a fetch.
    @Test
    void runSizeCapCoversAllFiles() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("d"));
        write(dir, "orgs.csv", "sourcedId,status,name,type\n" + "sch,active,A,school\n".repeat(20));
        write(dir, "courses.csv", "sourcedId,status,title\n" + "c,active,T\n".repeat(20));
        assertThat(new OneRosterCsvProvider(CsvReader.Limits.DEFAULT, 1_000_000)
                .fetch(Map.of("dir", "d", "baseDir", tmp.toString())).records()).hasSize(40);
        OneRosterCsvProvider small = new OneRosterCsvProvider(CsvReader.Limits.DEFAULT, 4_000);
        assertThatThrownBy(() -> small.fetch(Map.of("dir", "d", "baseDir", tmp.toString())))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("courses.csv")
                .hasMessageContaining("run size cap");
    }

    @Test
    void malformedFileReportsFileAndLineWithoutValues() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("bad"));
        write(dir, "users.csv", "sourcedId,status,role,givenName,familyName\n"
                + "u1,active,student,Jane,Doe\n"
                + "u2,active,student,Zelphinia,\"Quartermaine\n");
        assertThatThrownBy(() -> fetch("bad"))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("users.csv line 3")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Zelphinia").doesNotContain("Quartermaine"));
    }

    private List<RosterRecord> fetch(String dir) {
        return new OneRosterCsvProvider().fetch(Map.of("dir", dir, "baseDir", tmp.toString())).records();
    }

    private static List<RosterRecord> kinds(List<RosterRecord> records, String kind) {
        return records.stream().filter(r -> r.kind().equals(kind)).toList();
    }

    private static RosterRecord only(List<RosterRecord> records, String kind) {
        List<RosterRecord> k = kinds(records, kind);
        assertThat(k).as("records of kind %s", kind).hasSize(1);
        return k.getFirst();
    }

    private static void write(Path dir, String name, String content) throws IOException {
        Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
    }
}
