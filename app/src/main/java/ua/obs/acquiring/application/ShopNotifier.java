package ua.obs.acquiring.application;

/** Delivers one signed notification to the shop's address. True only for a 2xx answer. */
public interface ShopNotifier { boolean send(String url, byte[] secret, String body); }
