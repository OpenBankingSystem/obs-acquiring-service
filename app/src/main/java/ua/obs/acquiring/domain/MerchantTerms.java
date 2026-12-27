package ua.obs.acquiring.domain;

import java.util.UUID;

/** What the company signs. An online shop has a site, a physical one an address. mcc is the ISO 18245 business code. */
public record MerchantTerms(Channel channel, String name, String mcc, String siteUrl, String address, UUID settlementAccountId) {
    public MerchantTerms checked() {
        if (channel == null || settlementAccountId == null) throw AcquiringProblem.invalid("INVALID_MERCHANT");
        if (!Texts.line(name, 100)) throw AcquiringProblem.invalid("INVALID_NAME");
        if (mcc == null || !mcc.matches("[0-9]{4}")) throw AcquiringProblem.invalid("INVALID_MCC");
        if (channel == Channel.ONLINE ? address != null || !Texts.https(siteUrl, 255) : siteUrl != null) throw AcquiringProblem.invalid("INVALID_SITE_URL");
        if (channel == Channel.POS && !Texts.line(address, 255)) throw AcquiringProblem.invalid("INVALID_ADDRESS");
        return this;
    }
}
