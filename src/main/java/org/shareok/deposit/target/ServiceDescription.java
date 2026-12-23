package org.shareok.deposit.target;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** What a target advertises in its service document. */
public record ServiceDescription(List<CollectionInfo> collections) {

    public ServiceDescription {
        collections = List.copyOf(collections);
    }

    public Optional<CollectionInfo> collection(URI iri) {
        return collections.stream().filter(c -> c.iri().equals(iri)).findFirst();
    }

    public record CollectionInfo(URI iri, String title, Set<String> acceptPackaging, boolean mediation) {
        public CollectionInfo {
            acceptPackaging = Set.copyOf(acceptPackaging);
        }
    }
}
