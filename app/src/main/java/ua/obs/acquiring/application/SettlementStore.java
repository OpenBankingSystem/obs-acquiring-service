package ua.obs.acquiring.application;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ua.obs.acquiring.domain.Settlement;

/** Must be called inside a transaction. */
public interface SettlementStore {
    record Stored(UUID merchantId, long version, String fingerprint) { }
    record Posting(UUID accountId, UUID clientId, String bankOperationId, long amountMinor, String currency, LocalDate bookingDate) { }
    /** Item as it is shown; unknown means that no such payment or refund was ever reported here. */
    record ItemView(Settlement.ItemType type, String reference, UUID subjectId, long amountMinor, long feeMinor, boolean unknown) { }

    /** Serializes reports about one settlement. */
    Optional<Stored> lock(String bankSettlementId);
    /** Replaces an earlier version with its items. */
    void save(Settlement settlement, String fingerprint, List<Settlement.Item> items);
    List<Settlement> list(UUID clientId, UUID merchantId, LocalDate from, LocalDate to, int page, int size, LocalDate today);
    Optional<Settlement> find(UUID clientId, UUID id, LocalDate today);
    List<ItemView> items(UUID id, int after, int limit);
    long unknownItems(UUID id);
    /** Keeps only credits on accounts that some shop is settled to. */
    void postings(List<Posting> postings);
}
