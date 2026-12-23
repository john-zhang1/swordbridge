package org.shareok.deposit.vivo;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.shareok.deposit.credentials.CredentialProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The HTTP SPARQL client exists only when {@code deposit.vivo.base-url} is set. */
@Configuration
public class VivoConfig {

    @Bean
    @ConditionalOnProperty("deposit.vivo.base-url")
    @ConditionalOnMissingBean(SparqlClient.class)
    SparqlClient vivoSparqlClient(VivoProperties props, CredentialProvider credentials, ObjectMapper json) {
        return new VivoSparqlClient(props, credentials, json);
    }
}
