package ua.obs.acquiring.domain;

import java.time.Instant;

/** Actor is a user or employee UUID, a SPIFFE URI or a job name. */
public record HistoryEntry(long revision, String state, String action, String actor, String code, Instant at) { }
