package ua.obs.acquiring.interfaces.grpc;

import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import ua.obs.acquiring.domain.AcquiringProblem;

/** Status plus an ErrorInfo reason under domain obs.acquiring.v1. */
public final class GrpcErrors {
    private static final Logger LOG = LoggerFactory.getLogger(GrpcErrors.class);

    private GrpcErrors() { }

    public static StatusRuntimeException failure(Status status, String reason, String message) {
        var details = ErrorInfo.newBuilder().setDomain("obs.acquiring.v1").setReason(reason).build();
        return StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                .setCode(status.getCode().value()).setMessage(message).addDetails(Any.pack(details)).build());
    }

    public static StatusRuntimeException translate(RuntimeException error) {
        return switch (error) {
            case StatusRuntimeException grpc -> grpc;
            case AcquiringProblem problem -> switch (problem.kind()) {
                case INVALID -> failure(Status.INVALID_ARGUMENT, problem.code(), "Invalid request");
                case UNPROCESSABLE -> failure(Status.FAILED_PRECONDITION, problem.code(), "Precondition failed");
                case UNAUTHENTICATED -> failure(Status.UNAUTHENTICATED, problem.code(), "Authentication required");
                case FORBIDDEN -> failure(Status.PERMISSION_DENIED, problem.code(), "Access denied");
                case NOT_FOUND -> failure(Status.NOT_FOUND, problem.code(), "Not available");
                // Only these conflicts disappear by themselves; the caller repeats the same event.
                case CONFLICT -> failure(Set.of("ACCEPTANCE_NOT_RECORDED", "PAYMENT_NOT_KNOWN_YET").contains(problem.code()) ? Status.ABORTED : Status.FAILED_PRECONDITION, problem.code(), "Conflicting state");
                case UNAVAILABLE -> failure(Status.UNAVAILABLE, problem.code(), "Dependency unavailable");
            };
            case DataAccessException store -> failure(Status.UNAVAILABLE, "STORE_UNAVAILABLE", "Acquiring store unavailable");
            case CannotCreateTransactionException store -> failure(Status.UNAVAILABLE, "STORE_UNAVAILABLE", "Acquiring store unavailable");
            default -> {
                LOG.error("Acquiring operation failed: {}", error.getClass().getName());
                yield failure(Status.INTERNAL, "ACQUIRING_OPERATION_FAILED", "Operation failed");
            }
        };
    }
}
