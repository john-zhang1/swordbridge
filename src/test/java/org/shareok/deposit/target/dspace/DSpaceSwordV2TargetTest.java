package org.shareok.deposit.target.dspace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DSpaceSwordV2TargetTest {

    @Test
    void handleFromCanonicalUrls() {
        assertThat(DSpaceSwordV2Target.handleFromUrl("https://shareok.org/handle/11244/344001")).isEqualTo("11244/344001");
        assertThat(DSpaceSwordV2Target.handleFromUrl("http://localhost:4000/handle/123456789/343080"))
                .isEqualTo("123456789/343080");
        assertThat(DSpaceSwordV2Target.handleFromUrl("https://hdl.handle.net/11244.46/12")).isEqualTo("11244.46/12");
        assertThat(DSpaceSwordV2Target.handleFromUrl("https://shareok.org/")).isNull();
        assertThat(DSpaceSwordV2Target.handleFromUrl(null)).isNull();
    }

    @Test
    void fileNamesArePercentEncodedBecauseDSpaceDecodesThem() {
        DSpaceSwordV2Target t = new DSpaceSwordV2Target(null, null, null, null);
        assertThat(t.contentDisposition("résumé-量子.pdf"))
                .isEqualTo("attachment; filename=\"r%C3%A9sum%C3%A9-%E9%87%8F%E5%AD%90.pdf\"");
        assertThat(t.contentDisposition("a+b 100%.pdf")).isEqualTo("attachment; filename=\"a%2Bb%20100%25.pdf\"");
        assertThat(t.contentDisposition("plain.pdf")).isEqualTo("attachment; filename=\"plain.pdf\"");
    }
}
