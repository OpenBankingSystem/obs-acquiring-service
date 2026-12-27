package ua.obs.acquiring.application;

import java.util.UUID;
import ua.obs.acquiring.domain.Actor;
import ua.obs.acquiring.domain.SettlementAccount;

/** Account service, always with the acting user's own access. */
public interface CompanyAccounts {
    /** Throws FORBIDDEN for an account of another company or one hidden from the user. */
    SettlementAccount read(Actor actor, UUID accountId);
    /** User and account limits for debiting this amount. */
    boolean debitAllowed(Actor actor, UUID accountId, long amountMinor, String currency);
}
