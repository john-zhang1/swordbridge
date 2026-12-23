package org.shareok.deposit.vivo;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * {@code deposit.vivo.*}. The connector is active only when {@code base-url} is set.
 *
 * @param baseUrl             VIVO webapp root, e.g. {@code https://vivo.example.edu/}
 * @param namespace           the VIVO default namespace; only publication URIs inside it are queried
 * @param credentialRef       a VIVO account with USE_SPARQL_QUERY_API (reads)
 * @param updateCredentialRef a VIVO account with USE_SPARQL_UPDATE_API for the handle write-back
 *                            (plan 7.3: its own secret); defaults to {@code credentialRef}
 * @param linkLabel           label of the link written to the publication; default "Full text in
 *                            &lt;repository name&gt;" (the deposit target's profile {@code name})
 */
@ConfigurationProperties("deposit.vivo")
public record VivoProperties(URI baseUrl, String namespace, String credentialRef, Duration requestTimeout,
                             String updateCredentialRef, String linkLabel) {

    /** Configuration binds through this one (the record has a second, shorter constructor). */
    @ConstructorBinding
    public VivoProperties {
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(60) : requestTimeout;
        updateCredentialRef = updateCredentialRef == null || updateCredentialRef.isBlank() ? credentialRef
                : updateCredentialRef;
        linkLabel = linkLabel == null || linkLabel.isBlank() ? null : linkLabel;
    }

    public VivoProperties(URI baseUrl, String namespace, String credentialRef, Duration requestTimeout) {
        this(baseUrl, namespace, credentialRef, requestTimeout, null, null);
    }

    public URI queryEndpoint() {
        return endpoint("api/sparqlQuery");
    }

    public URI updateEndpoint() {
        return endpoint("api/sparqlUpdate");
    }

    private URI endpoint(String path) {
        String base = baseUrl.toString();
        return URI.create(base.endsWith("/") ? base + path : base + "/" + path);
    }
}
