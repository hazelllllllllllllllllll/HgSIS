package org.hydrogen.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class CsvReaderTest {

    private static CsvReader csv(String text) {
        return CsvReader.open(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), "test.csv");
    }

    @Test
    void stripsBomNormalizesHeaderAndReadsQuotedFields() {
        try (CsvReader r = csv("﻿ SourcedId ,Name,Note\r\n"
                + "s1,\"Doe, Jane\",\"She said \"\"hi\"\"\"\r\n"
                + "s2,Plain,\r\n")) {
            assertThat(r.header()).containsExactly("sourcedid", "name", "note");
            List<CsvReader.Row> rows = r.readAll();
            assertThat(rows).hasSize(2);
            assertThat(rows.get(0).get("SourcedId")).isEqualTo("s1");
            assertThat(rows.get(0).get("name")).isEqualTo("Doe, Jane");
            assertThat(rows.get(0).get("note")).isEqualTo("She said \"hi\"");
            assertThat(rows.get(1).get("note")).isEmpty();
            assertThat(rows.get(0).lineNumber()).isEqualTo(2);
            assertThat(rows.get(1).lineNumber()).isEqualTo(3);
        }
    }

    @Test
    void embeddedLineBreaksKeepRecordStartLineAndAdvanceLaterLines() {
        try (CsvReader r = csv("a,b\n1,\"line one\nline two\"\n2,x\n\n3,y")) {
            List<CsvReader.Row> rows = r.readAll();
            assertThat(rows).extracting(CsvReader.Row::lineNumber).containsExactly(2L, 4L, 6L);
            assertThat(rows.get(0).get("b")).isEqualTo("line one\nline two");
            assertThat(rows.get(2).get("b")).isEqualTo("y");
        }
    }

    @Test
    void rowToStringShowsColumnsButNotValues() {
        try (CsvReader r = csv("first,last\nZelphinia,Quartermaine\n")) {
            assertThat(r.next().toString()).contains("line 2").contains("first").doesNotContain("Zelphinia");
        }
    }

    @Test
    void lfCrlfAndCrOnlyEndingsAgree() {
        for (String eol : List.of("\n", "\r\n", "\r")) {
            try (CsvReader r = csv("a,b" + eol + "1,2" + eol + "3,4" + eol)) {
                assertThat(r.readAll()).extracting(row -> row.get("b")).containsExactly("2", "4");
            }
        }
    }

    @Test
    void literalQuoteInsideUnquotedFieldIsKept() {
        try (CsvReader r = CsvReader.open(new StringReader("h\n5'10\"\n"), "t")) {
            assertThat(r.next().get("h")).isEqualTo("5'10\"");
        }
    }

    @Test
    void wrongFieldCountNamesLineButNotValues() {
        try (CsvReader r = csv("first,last\nJane,Doe\nSECRETNAME,Doe,extra\n")) {
            r.next();
            assertThatThrownBy(r::next)
                    .isInstanceOf(CsvFormatException.class)
                    .hasMessageContaining("test.csv line 3")
                    .hasMessageContaining("expected 2 fields but found 3")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("SECRETNAME"))
                    .satisfies(e -> assertThat(((CsvFormatException) e).lineNumber()).isEqualTo(3));
        }
    }

    @Test
    void unterminatedQuoteIsReportedAtRecordStart() {
        try (CsvReader r = csv("a,b\n1,2\n3,\"SECRET never closed\n4,5\n")) {
            r.next();
            assertThatThrownBy(r::next)
                    .isInstanceOf(CsvFormatException.class)
                    .hasMessageContaining("line 3")
                    .hasMessageContaining("unterminated")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("SECRET"));
        }
    }

    @Test
    void recordCharCapStopsRunawayQuotes() {
        String text = "a\n\"" + "x".repeat(500);
        try (CsvReader r = CsvReader.open(new StringReader(text), "big.csv", new CsvReader.Limits(10, 100, 10))) {
            assertThatThrownBy(r::next).isInstanceOf(CsvFormatException.class).hasMessageContaining("100 characters");
        }
    }

    @Test
    void rowCapIsEnforced() {
        try (CsvReader r = CsvReader.open(new StringReader("a\n1\n2\n3\n"), "rows.csv", new CsvReader.Limits(2, 100, 10))) {
            r.next();
            r.next();
            assertThatThrownBy(r::next).isInstanceOf(CsvFormatException.class).hasMessageContaining("line 4");
        }
    }

    @Test
    void duplicateAndBlankHeadersAreRejected() {
        assertThatThrownBy(() -> csv("id,ID\n1,2\n")).isInstanceOf(CsvFormatException.class).hasMessageContaining("duplicate");
        assertThatThrownBy(() -> csv("id,,x\n")).isInstanceOf(CsvFormatException.class).hasMessageContaining("blank");
        assertThatThrownBy(() -> csv("")).isInstanceOf(CsvFormatException.class).hasMessageContaining("empty");
    }

    @Test
    void invalidUtf8IsReportedNotReplaced() {
        byte[] bytes = {'a', '\n', (byte) 0xC3, (byte) 0x28, '\n'};
        // The decoder reads ahead, so the error may surface while the header is being read.
        assertThatThrownBy(() -> {
                    try (CsvReader r = CsvReader.open(new ByteArrayInputStream(bytes), "bad.csv")) {
                        r.readAll();
                    }
                })
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("UTF-8");
    }

    // C-1: a literal quote in an unquoted field used to copy the whole field, so parse time grew quadratically.
    @Test
    void manyLiteralQuotesInAnUnquotedFieldParseInLinearTime() {
        String field = "a" + "\"".repeat(900_000);
        String text = "h\n" + field + "\n";
        CsvReader.Row row = assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            try (CsvReader r = CsvReader.open(new StringReader(text), "q.csv")) {
                return r.next();
            }
        });
        assertThat(row.get("h")).hasSize(900_001);
    }

    @Test
    void quoteAfterLeadingWhitespaceStillOpensAQuotedField() {
        try (CsvReader r = CsvReader.open(new StringReader("a,b\n  \"x,y\",z\n"), "t")) {
            CsvReader.Row row = r.next();
            assertThat(row.get("a")).isEqualTo("x,y");
            assertThat(row.get("b")).isEqualTo("z");
        }
    }

    // M-1: a headerless export turns the first data row into the header; a duplicate must not echo it.
    @Test
    void duplicateHeaderReportsColumnPositionNotText() {
        assertThatThrownBy(() -> csv("Quartermaine,Zelphinia,2010-01-01,Quartermaine\nS1,x,y,z\n"))
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("header column 4 duplicates column 1")
                .satisfies(e -> assertThat(e.getMessage().toLowerCase())
                        .doesNotContain("quartermaine").doesNotContain("zelphinia").doesNotContain("2010"));
    }

    // M-2: a quoted empty value is data, not a blank line.
    @Test
    void quotedEmptyRecordInSingleColumnFileIsKept() {
        try (CsvReader r = csv("id\nA\n\"\"\n\nB\n")) {
            List<CsvReader.Row> rows = r.readAll();
            assertThat(rows).extracting(row -> row.get("id")).containsExactly("A", "", "B");
            assertThat(rows).extracting(CsvReader.Row::lineNumber).containsExactly(2L, 3L, 5L);
        }
    }

    // I-1: Row.get uses the same Unicode-aware strip() as header names, and keeps control characters for the
    // planner to refuse instead of trim()ming them away.
    @Test
    void rowGetStripsUnicodeWhitespaceButKeepsControlCharacters() {
        try (CsvReader r = CsvReader.open(new StringReader("a,b\n\u2003X\u3000,\u0000S1\u0001\n"), "t")) {
            CsvReader.Row row = r.next();
            assertThat(row.get("a")).isEqualTo("X");
            assertThat(row.get("b")).isEqualTo("\u0000S1\u0001");
        }
    }

    // I-5: per-file and per-run character caps.
    @Test
    void perFileCharacterCapRefusesCleanly() {
        StringBuilder text = new StringBuilder("a,b\n");
        for (int i = 0; i < 1000; i++) {
            text.append("SECRET").append(i).append(",x\n");
        }
        try (CsvReader r = CsvReader.open(new StringReader(text.toString()), "big.csv",
                new CsvReader.Limits(10_000, 1000, 10, 5_000))) {
            assertThatThrownBy(r::readAll)
                    .isInstanceOf(CsvFormatException.class)
                    .hasMessageContaining("big.csv line")
                    .hasMessageContaining("per-file size cap of 5000")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("SECRET"));
        }
    }

    @Test
    void manyTinyCellsAreChargedTheirOverhead() {
        // 2 000 empty cells are only 2 000 commas, but each cell costs heap; the cap must see that.
        StringBuilder text = new StringBuilder("a");
        for (int i = 1; i < 500; i++) {
            text.append(",a").append(i);
        }
        text.append('\n');
        for (int row = 0; row < 4; row++) {
            text.append(",".repeat(499)).append('\n');
        }
        int chars = text.length();
        // Without the per-cell charge the whole file is well under the cap.
        assertThatThrownBy(() -> {
                    try (CsvReader r = CsvReader.open(new StringReader(text.toString()), "cells.csv",
                            new CsvReader.Limits(100, 10_000, 1000, chars * 4L))) {
                        r.readAll();
                    }
                })
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("size cap");
    }

    @Test
    void runBudgetIsSharedAcrossFiles() {
        CsvReader.Budget budget = new CsvReader.Budget(400);
        String file = "a,b\n1,2\n3,4\n";
        try (CsvReader first = CsvReader.open(new StringReader(file), "one.csv", CsvReader.Limits.DEFAULT, budget)) {
            assertThat(first.readAll()).hasSize(2);
        }
        assertThat(budget.used()).isPositive();
        assertThatThrownBy(() -> {
                    for (int i = 0; i < 10; i++) {
                        try (CsvReader next = CsvReader.open(new StringReader(file), "two.csv",
                                CsvReader.Limits.DEFAULT, budget)) {
                            next.readAll();
                        }
                    }
                })
                .isInstanceOf(CsvFormatException.class)
                .hasMessageContaining("two.csv")
                .hasMessageContaining("run size cap of 400");
    }

    @Test
    void defaultCapsAreDocumentedValues() {
        assertThat(CsvReader.Limits.DEFAULT.maxTotalChars()).isEqualTo(CsvReader.Limits.DEFAULT_MAX_TOTAL_CHARS);
        assertThat(new CsvReader.Limits(5, 5, 5).maxTotalChars()).isEqualTo(CsvReader.Limits.DEFAULT_MAX_TOTAL_CHARS);
        assertThat(CsvReader.Budget.DEFAULT_MAX_RUN_CHARS).isGreaterThan(CsvReader.Limits.DEFAULT_MAX_TOTAL_CHARS);
        // The run default is at most a quarter of the heap, even on a small heap. It bounds input only; the
        // planner caps findings separately (see CutoverPlannerHardeningTest).
        long runDefault = CsvReader.Budget.defaultRun().max();
        assertThat(runDefault).isLessThanOrEqualTo(CsvReader.Budget.DEFAULT_MAX_RUN_CHARS)
                .isLessThanOrEqualTo(Runtime.getRuntime().maxMemory() / 4);
        assertThat(CsvReader.Budget.defaultRunChars(8L * 1024 * 1024 * 1024)).isEqualTo(CsvReader.Budget.DEFAULT_MAX_RUN_CHARS);
        assertThat(CsvReader.Budget.defaultRunChars(400L * 1024 * 1024)).isEqualTo(100L * 1024 * 1024);
        assertThat(CsvReader.Budget.defaultRunChars(64L * 1024 * 1024)).isEqualTo(16L * 1024 * 1024);
        assertThat(CsvReader.Budget.defaultRunChars(1024)).isEqualTo(256);
        assertThat(CsvReader.Budget.defaultRunChars(2)).isEqualTo(1);
    }
}
