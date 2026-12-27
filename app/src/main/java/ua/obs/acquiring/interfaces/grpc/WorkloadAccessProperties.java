package ua.obs.acquiring.interfaces.grpc;

import java.util.Collections;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Exact SPIFFE URI SANs. An empty list denies everyone; the processing may never decide on applications. */
@ConfigurationProperties("acquiring.grpc")
public record WorkloadAccessProperties(Set<String> bankConnectors, Set<String> backoffice) {
    public WorkloadAccessProperties {
        bankConnectors = bankConnectors == null ? Set.of() : Set.copyOf(bankConnectors);
        backoffice = backoffice == null ? Set.of() : Set.copyOf(backoffice);
        if (!Collections.disjoint(bankConnectors, backoffice)) throw new IllegalArgumentException("Backoffice and bank connectors must be different workloads");
    }
}
