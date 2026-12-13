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

        List<RosterRecord> records = new OneRosterCsvProvider().fetch(Map.of("dir", dir.toString())).records();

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

        List<RosterRecord> records = new OneRosterCsvProvider().fetch(Map.of("dir", dir.toString())).records();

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

        assertThatThrownBy(() -> p.fetch(Map.of("dir", base + "/district42/../../secret")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("..");
        assertThatThrownBy(() -> p.fetch(Map.of("dir", "..\\secret", "baseDir", base.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("..");
        assertThatThrownBy(() -> p.fetch(Map.of("dir", outside.toString(), "baseDir", base.toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside");
        assertThatThrownBy(() -> p.fetch(Map.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        assertThatThrownBy(() -> p.fetch(Map.of("dir", tmp.resolve("nope").toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a directory");
        assertThatThrownBy(() -> p.fetch(Map.of("dir", Files.createDirectory(tmp.resolve("empty")).toString())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no OneRoster CSV files");

        try {
            Files.createSymbolicLink(base.resolve("escape"), outside);
            assertThatThrownBy(() -> p.fetch(Map.of("dir", "escape", "baseDir", base.toString())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("outside");
        } catch (UnsupportedOperationException | IOException ignored) {
            // Symlinks need extra rights on some Windows hosts; the '..' checks above still apply.
        }

        assertThat(p.fetch(Map.of("dir", "district42", "baseDir", base.toString())).records())
                .extracting(RosterRecord::kind)
                .containsExactly("school");
    }

    @Test
    void malformedFileReportsFileAndLineWithoutValues() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("bad"));
        write(dir, "users.csv", "sourcedId,status,role,givenName,familyName\n"
                + "u1,active,student,Jane,Doe\n"
                + "u2,active,student,Zelphinia,\"Quartermaine\n");
        assertThatThrownBy(() -> new OneRosterCsvProvider().fetch(Map.of("dir", dir.toString())))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("users.csv line 3")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("Zelphinia").doesNotContain("Quartermaine"));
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
