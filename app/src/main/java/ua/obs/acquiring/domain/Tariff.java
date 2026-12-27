package ua.obs.acquiring.domain;

/** Commission of the bank: hundredths of a percent plus a fixed part of every payment. */
public record Tariff(int rateBasisPoints, long fixedFeeMinor) {
    public Tariff { if (rateBasisPoints < 0 || rateBasisPoints > 10_000 || fixedFeeMinor < 0) throw AcquiringProblem.invalid("INVALID_TARIFF"); }
}
