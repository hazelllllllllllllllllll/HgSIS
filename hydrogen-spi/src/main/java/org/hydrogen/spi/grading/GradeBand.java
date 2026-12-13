package org.hydrogen.spi.grading;

import java.math.BigDecimal;
import java.util.Objects;

/** One band of a district grading scale, with unweighted points and the honors / AP-IB-dual quality points. */
public record GradeBand(String letter, BigDecimal minPercent, BigDecimal gpaPoints, BigDecimal honorsGpaPoints,
                        BigDecimal apGpaPoints, boolean earnsCredit) {
    public GradeBand {
        Objects.requireNonNull(letter, "letter");
        Objects.requireNonNull(gpaPoints, "gpaPoints");
        Objects.requireNonNull(honorsGpaPoints, "honorsGpaPoints");
        Objects.requireNonNull(apGpaPoints, "apGpaPoints");
    }
}
