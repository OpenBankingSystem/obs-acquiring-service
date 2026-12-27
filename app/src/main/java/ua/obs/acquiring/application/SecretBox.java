package ua.obs.acquiring.application;

import java.util.UUID;

/** Encrypts the notification secret of a shop; the shop's ID is bound to the ciphertext. */
public interface SecretBox {
    byte[] seal(UUID merchantId, byte[] secret);
    byte[] open(UUID merchantId, byte[] sealed);
}
