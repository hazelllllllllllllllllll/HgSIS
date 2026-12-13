package org.hydrogen.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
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
}
