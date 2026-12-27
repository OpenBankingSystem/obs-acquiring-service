package ua.obs.acquiring.domain;

/** SUBMITTED waits for the bank; only an ACTIVE shop takes new online payments. */
public enum MerchantState { DRAFT, READY, SUBMITTED, ACTIVE, SUSPENDED, REJECTED, CLOSED, CANCELLED }
