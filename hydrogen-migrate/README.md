# hydrogen-migrate

A cutover tool that runs once per district and is thrown away afterwards. It has two parts:

- **`OneRosterCsvProvider`** (`oneroster-csv`) reads a OneRoster 1.1 or 1.2 CSV directory into SPI roster records.
- **`CutoverMigrationPlanner`** reads a legacy SIS CSV export, runs fail-closed preflight checks, and produces a deterministic reconciliation report with a content digest.

The module is pure JVM. It depends only on `hydrogen-spi`, with no Spring, JDBC, JPA or Jackson 2, and `MigrateBoundaryArchitectureTest` enforces that.

## Open enrollments and overlap

The FTE limits come from `FteRules`:

- total FTE at most 1.00
- nonpublic shared time at most 0.75
- at most one primary enrollment

They apply to what a student holds on **any single day** of a school year.

- **With a profile `cutoverDate`,** only open enrollments take part. An enrollment is open when its exit date is blank, or on or after the cutover date (inclusive).
- **Without a `cutoverDate`,** every enrollment of the year takes part.
- **A same-day handoff is not an overlap.** When two enrollments are compared, one's exit date equal to the other's entry date counts as a handoff. A transfer recorded as exit 12/01 and entry 12/01 passes. For an overlap, they must share at least one day beyond the handoff day, so exit 12/02 against entry 12/01 overlaps.
- **A blank exit date** means the student is still enrolled.
- **An enrollment that enters and exits on the same day** occupies that day.

Two primary 1.00-FTE enrollments with identical ranges are always refused.

## Other fail-closed rules

- **Directories.** `oneroster-csv` requires `baseDir`, and `dir` must be relative to it. Absolute, UNC and drive-letter paths are refused before any filesystem call. Symlinked CSV files are never followed.
- **Bad references.** A roster with users whose role is unknown, or with enrollments pointing at a missing user or class, is refused as a whole (`ROSTER_INTEGRITY`).
- **Missing check columns.** A missing `state_student_id`, `exit_date` or `school_year` column is refused (`MISSING_COLUMN`) unless the profile declares the field absent.
- **Identifiers.** Duplicate checks compare identifiers after folding (NFKC, then spacing, format and control characters removed, then case-folded). A cross-file reference that matches a student only after folding is refused (`STUDENT_ID_VARIANT`).
- **Size caps.** Input is capped per file and per run. The run cap defaults to a quarter of the heap.
- **No student data in messages.** Findings and errors name files, lines and canonical fields only, never cell values.
