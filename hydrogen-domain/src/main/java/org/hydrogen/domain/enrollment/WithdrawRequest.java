package org.hydrogen.domain.enrollment;

import java.time.LocalDate;

/** A withdrawal: the last day of the enrollment and the reason, as the state's exit code. */
public record WithdrawRequest(LocalDate date, String exitCode) {}
