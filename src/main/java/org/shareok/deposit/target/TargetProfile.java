package org.shareok.deposit.target;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

/**
 * One repository in one environment ("Target profile"). Loaded from YAML; holds
 * only a reference to the credential, never the credential itself.
 *
 * @param adapter        which implementation to use: {@code swordv2} or {@code dspace-swordv2}
 * @param credentialRef  where {@link org.shareok.deposit.credentials.CredentialProvider} finds the secret
 * @param onBehalfOf     send the depositor in On-Behalf-Of
 * @param collections    named collection IRIs; {@code default} is required
 * @param restApi        the repository's REST API root, for lookups SWORD cannot do (DSpace: the DOI
 *                       duplicate check); optional
 * @param itemUrlBase    prefix that turns an item identifier into a link for people, e.g.
 *                       {@code https://hdl.handle.net/} for DSpace handles
 * @param name           the repository's name as people know it ("SHAREOK"), used in every page
 *                       and message; defaults to the id
 * @param description    one line for the help page, e.g. "the University of Oklahoma's institutional
 *                       repository"; optional
 * @param fallbackLogin  the designated account (DSpace: EPerson email) that deposits On-Behalf-Of
 *                       researchers who have no account or no collection here; overrides
 *                       {@code deposit.fallback-repository-login}; optional (then such researchers
 *                       are told to contact the library)
 * @param metadataOnly   the repository accepts deposits without files; default false
 */
public record TargetProfile(
        String id,
        String adapter,
        URI serviceDocument,
        String credentialRef,
        boolean onBehalfOf,
        Packaging packaging,
        long maxFileSizeMb,
        Map<String, URI> collections,
        String crosswalk,
        Duration requestTimeout,
        URI restApi,
        String itemUrlBase,
        String name,
        String description,
        String fallbackLogin,
        boolean metadataOnly) {

    public TargetProfile {
        if (packaging == null) {
            packaging = new Packaging(null, null);
        }
        if (requestTimeout == null) {
            // Generous: DSpace authenticates every SWORD call and tries LDAP first.
            requestTimeout = Duration.ofSeconds(180);
        }
        collections = collections == null ? Map.of() : Map.copyOf(collections);
        itemUrlBase = itemUrlBase == null ? "https://hdl.handle.net/" : itemUrlBase;
        name = name == null || name.isBlank() ? id : name.strip();
        fallbackLogin = fallbackLogin == null || fallbackLogin.isBlank() ? null : fallbackLogin.strip();
    }

    public TargetId targetId() {
        return new TargetId(id);
    }

    public URI defaultCollection() {
        URI uri = collections.get("default");
        if (uri == null) {
            throw new IllegalStateException("target " + id + " has no default collection");
        }
        return uri;
    }

    public record Packaging(String entry, String media) {
        public static final String BINARY = "http://purl.org/net/sword/package/Binary";

        public Packaging {
            entry = entry == null ? "atom-dcterms" : entry;
            media = media == null ? BINARY : media;
        }
    }
}
