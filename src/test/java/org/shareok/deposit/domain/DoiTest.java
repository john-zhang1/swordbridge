package org.shareok.deposit.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DoiTest {

    @Test
    void everyFormShareokUsesNormalisesToOneKey() {
        String key = "10.1080/23311886.2018.1426281";
        for (String v : new String[]{"10.1080/23311886.2018.1426281", "https://doi.org/10.1080/23311886.2018.1426281",
                "http://dx.doi.org/10.1080/23311886.2018.1426281", "doi: 10.1080/23311886.2018.1426281",
                "DOI:10.1080/23311886.2018.1426281", "doi.org/10.1080/23311886.2018.1426281",
                " HTTPS://DOI.ORG/10.1080/23311886.2018.1426281 "}) {
            assertThat(Doi.key(v)).as(v).isEqualTo(key);
        }
        assertThat(Doi.key("10.1/ABC")).isEqualTo(Doi.key("10.1/abc"));
        assertThat(Doi.bare("10.1/ABC")).as("case kept for display").isEqualTo("10.1/ABC");
    }

    @Test
    void nonDoisAreRejected() {
        assertThat(Doi.key("https://hdl.handle.net/11244/1")).isNull();
        assertThat(Doi.key("10.1/has space")).isNull();
        assertThat(Doi.key("11.1234/x")).isNull();
        assertThat(Doi.key(null)).isNull();
        assertThat(Doi.url("doi:10.1234/x")).isEqualTo("https://doi.org/10.1234/x");
    }
}
