package org.shareok.deposit.vivo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class VivoIriTest {

    static final String NS = "https://vivo.example.edu/individual/";

    @Test
    void acceptsVivoIndividuals() {
        assertThat(VivoIri.parse(NS + "n12345", NS).toSparql()).isEqualTo("<" + NS + "n12345>");
        assertThat(VivoIri.parse("  " + NS + "pub_2026.v-1 ", NS).toString()).isEqualTo(NS + "pub_2026.v-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://other.example.edu/individual/n1",
            "http://vivo.example.edu/individual/n1",        // scheme differs from the namespace
            NS,                                             // no local name
            NS + "n1> } ; DROP ALL",
            NS + "n1>",
            NS + "n1 n2",
            NS + "n1#frag",
            NS + "n1/sub",
            NS + "n1?x=1",
            NS + "n1\"",
            NS + "n1\nx",
            NS + "n1{}",
            NS + "-n1",
            NS + "名前"})
    void rejectsAnythingElse(String candidate) {
        assertThatThrownBy(() -> VivoIri.parse(candidate, NS)).isInstanceOf(VivoIri.InvalidPublicationUriException.class);
    }

    @Test
    void namespaceMustBeConfiguredProperly() {
        assertThatThrownBy(() -> VivoIri.parse(NS + "n1", "https://vivo.example.edu/individual"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> VivoIri.parse(null, NS)).isInstanceOf(VivoIri.InvalidPublicationUriException.class);
    }
}
