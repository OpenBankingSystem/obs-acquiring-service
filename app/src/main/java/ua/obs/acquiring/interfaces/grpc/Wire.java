package ua.obs.acquiring.interfaces.grpc;

import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Timestamps;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import ua.obs.acquiring.domain.AcquiringProblem;

final class Wire {
    private Wire() { }
    static UUID uuid(String value) {
        try {
            var id = UUID.fromString(value);
            if (id.toString().equals(value)) return id;
        } catch (IllegalArgumentException malformed) { /* reported below */ }
        throw AcquiringProblem.invalid("INVALID_IDENTIFIER");
    }
    /** PostgreSQL keeps microseconds; a repeated report must stay equal to the stored one. */
    static Instant instant(boolean present, Timestamp value) {
        if (!present || !Timestamps.isValid(value)) throw AcquiringProblem.invalid("INVALID_TIME");
        return Instant.ofEpochSecond(value.getSeconds(), value.getNanos()).truncatedTo(ChronoUnit.MICROS);
    }
    static Timestamp timestamp(Instant value) { return Timestamp.newBuilder().setSeconds(value.getEpochSecond()).setNanos(value.getNano()).build(); }
    static LocalDate date(String value) { try { return LocalDate.parse(value); } catch (DateTimeException malformed) { throw AcquiringProblem.invalid("INVALID_DATE"); } }
    /** Turns PREFIX_NAME of the contract into the constant NAME; the unspecified value is refused. */
    static <T extends Enum<T>> T named(Class<T> type, Enum<?> value, String prefix) {
        try { return Enum.valueOf(type, value.name().substring(prefix.length())); }
        catch (IllegalArgumentException | StringIndexOutOfBoundsException unknown) { throw AcquiringProblem.invalid("INVALID_VALUE"); }
    }
}
