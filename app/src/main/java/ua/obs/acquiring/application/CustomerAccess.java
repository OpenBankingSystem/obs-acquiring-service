package ua.obs.acquiring.application;

import java.util.UUID;
import ua.obs.acquiring.domain.Actor;

/** Identity from Auth and permissions from Corporate Access; nothing is cached. */
public interface CustomerAccess {
    Actor authenticate(String token);
    /** Throws FORBIDDEN without the permission. The resource ID is null for company-wide actions. */
    void require(Actor actor, String feature, String action, UUID resourceId);
}
