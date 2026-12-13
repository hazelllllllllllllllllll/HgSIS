# hydrogen-migrate

A cutover tool that runs once per district and is thrown away afterwards. It has two parts:

- **`OneRosterCsvProvider`** (`oneroster-csv`) reads a OneRoster 1.1 or 1.2 CSV directory into SPI roster records.
- **`CutoverMigrationPlanner`** reads a legacy SIS CSV export, runs fail-closed preflight checks, and produces a deterministic reconciliation report with a content digest.

The module is pure JVM. It depends only on `hydrogen-spi`, with no Spring, JDBC, JPA or Jackson 2, and `MigrateBoundaryArchitectureTest` enforces that.

## Open enrollments and overlap

`cutoverDate` decides only which enrollments are **open**, meaning imported as active. They make up the total open FTE in the report.

- **With a `cutoverDate`,** an enrollment is open when its exit date is blank, or on or after the cutover date (inclusive).
- **Without one,** an enrollment is open when its exit date is blank.

The FTE limits come from `FteRules`:

- total FTE at most 1.00
- nonpublic shared time at most 0.75
- at most one primary enrollment

They are checked over **every enrollment row of each school year in the export, whatever the `cutoverDate`**, at any single moment. So two identical primary 1.00-FTE enrollments from 2026-09-01 to 2027-06-30 are refused even with a summer cutover on 2027-07-15.

When two enrollments are compared:

- **An exit date equal to the other's entry date is a handoff, not an overlap.** This holds even when either enrollment is a same-day one (entry equal to exit).
  - A transfer recorded as exit 12/01 and entry 12/01 passes.
  - So does the chain: one enrollment exits 12/01, a same-day enrollment runs on 12/01, and another enters 12/01.
- **Ranges overlap when they share any time beyond the handoff day,** so exit 12/02 against entry 12/01 overlaps.
- **Two enrollments with identical ranges always overlap,** including two identical same-day enrollments.
- **A same-day enrollment strictly inside another's range overlaps it.**
- **A blank exit date** means the student is still enrolled.

The finding codes `FTE_TOTAL_EXCEEDED`, `NONPUBLIC_FTE_EXCEEDED` and `MULTIPLE_OPEN_PRIMARY` keep their names. Their messages say "concurrent".

## Other fail-closed rules

- **Directories.** `oneroster-csv` requires `baseDir`, and `dir` must be relative to it. Absolute, UNC and drive-letter paths are refused before any filesystem call.
- **Links.** Symlinked CSV files are never followed. Where the filesystem reports link counts (`unix:nlink`), files with more than one hard link are refused.
- **Directory swaps.** Swapping a directory for a link between the checks and the open would require write access to `baseDir`. Keep `baseDir` writable only by the import service account.
- **Bad references.** A roster is refused as a whole (`ROSTER_INTEGRITY`) if any of these is found:
  - a user whose role is unknown or blank
  - an enrollment pointing at a missing user or class
  - a blank `sourcedId` in any file, or a blank `userSourcedId` or `classSourcedId` (`MISSING_ID`)

  The refusal lists up to 20 problems by file and line, without values.
- **Missing check columns.** A missing `state_student_id`, `exit_date` or `school_year` column is refused (`MISSING_COLUMN`) unless the profile declares the field absent.
- **Identifier length.** Identifiers longer than 64 characters are refused before any normalisation (`INVALID_ID_LENGTH`).
- **Identifier characters.** Identifiers holding a control or format character, or a space other than U+0020, are refused (`INVALID_ID_CHARACTER`).
- **Control characters.** Any other mapped field holding a C0 or C1 control character other than tab is refused (`INVALID_CHARACTER`).
- **Duplicate identifiers.** Duplicate checks compare identifiers after folding: NFKC, then spacing, format and control characters removed, then case-folded.
- **Variant references.** A cross-file reference that matches a student only after folding is refused (`STUDENT_ID_VARIANT`).
- **Known limitation: look-alike letters.** Letters that look the same in different scripts, such as Cyrillic С and Latin C, are not folded together.
- **Size caps.** Input is capped per file and per run. The run cap defaults to a quarter of the heap, at most 512M characters, even on a small heap. Growth from NFC normalisation counts against it.
- **Finding caps.** The report keeps at most 1,000 findings per file and code, those with the lowest line numbers. It counts the rest ("and N more not listed"), and they still block the cutover.
- **No student data in messages.** Findings and errors name files, lines and canonical fields only, never cell values.
