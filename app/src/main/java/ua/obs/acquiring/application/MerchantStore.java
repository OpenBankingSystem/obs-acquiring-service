package ua.obs.acquiring.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ua.obs.acquiring.domain.*;

/** Must be called inside a transaction. */
public interface MerchantStore {
    record Key(UUID id, String name, String ending, UUID createdBy, Instant createdAt, Instant revokedAt) { }
    record Terminal(String id, UUID merchantId, long version, String state, String model, String address) { }

    Merchant insert(Merchant merchant);
    /** Throws CONFLICT for a processing ID of another shop. */
    void update(Merchant merchant);
    Optional<Merchant> find(UUID clientId, UUID id);
    Optional<Merchant> lock(UUID clientId, UUID id);
    Optional<Merchant> lock(UUID id);
    Optional<Merchant> byProcessingId(String processingMerchantId);
    List<Merchant> list(UUID clientId);
    /** For the bank: oldest first, after the given ID. */
    List<Merchant> byState(MerchantState state, UUID after, int limit);

    void callback(UUID id, String url);
    void callbackSecret(UUID id, byte[] sealed);
    Optional<byte[]> callbackSecret(UUID id);

    Key addKey(UUID merchantId, String name, String hash, String ending, UUID user, Instant now);
    List<Key> keys(UUID merchantId);
    boolean revokeKey(UUID merchantId, UUID keyId, Instant now);
    Optional<Merchant> byKey(String hash);

    /** An older version changes nothing; returns the stored version. */
    long terminal(Terminal terminal);
    List<Terminal> terminals(UUID clientId);

    void saveEvidence(UUID subjectId, SigningEvidence evidence);
    SigningEvidence evidence(UUID subjectId);
    void record(UUID subjectId, HistoryEntry entry);
    List<HistoryEntry> history(UUID subjectId);
}
