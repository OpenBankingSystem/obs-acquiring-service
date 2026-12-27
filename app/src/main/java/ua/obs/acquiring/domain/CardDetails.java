package ua.obs.acquiring.domain;

/** All that is ever known here about a card. */
public record CardDetails(String maskedNumber, String scheme, String authorizationCode, String rrn, ThreeDSecure threeDSecure) {
    public record ThreeDSecure(String version, String status, String eci) {
        public ThreeDSecure {
            if (version == null || !version.matches("[0-9]{1,2}(\\.[0-9]{1,2}){1,2}") || status == null || !status.matches("[YNUACRI]") || eci != null && !eci.matches("[0-9]{1,2}"))
                throw AcquiringProblem.invalid("INVALID_THREE_D_SECURE");
        }
    }
    public CardDetails {
        // A number that is not masked is refused before anything is stored or logged.
        if (maskedNumber == null || !maskedNumber.matches("[0-9]{6}\\*{2,9}[0-9]{4}") || scheme == null || !scheme.matches("[A-Z][A-Z0-9_]{1,31}")
                || authorizationCode != null && !authorizationCode.matches("[A-Z0-9]{1,12}") || rrn != null && !rrn.matches("[A-Z0-9]{1,12}")) throw AcquiringProblem.invalid("INVALID_CARD_DETAILS");
    }
}
