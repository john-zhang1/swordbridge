package org.shareok.deposit.xml;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.shareok.deposit.target.TargetMetadata;
import org.shareok.deposit.target.TargetMetadata.Field;
import org.w3c.dom.Element;

class AtomEntryWriterTest {

    private static Field dc(String term, String value) {
        return new Field(TargetMetadata.DCTERMS, term, value);
    }

    @Test
    void escapesValuesAndKeepsAuthorOrder() {
        TargetMetadata md = new TargetMetadata(List.of(
                dc("title", "Quantum <dots> & \"wires\""),
                dc("creator", "李, 伟"),
                dc("creator", "Øvergård, Åse"),
                dc("creator", "Smith, John & <Co>"),
                dc("abstract", "a < b ]]> c")));
        String xml = AtomEntryWriter.write(md, "slug-1", Instant.parse("2026-11-11T00:00:00.123Z"));

        Element root = SafeXml.parse(xml.getBytes(StandardCharsets.UTF_8)).getDocumentElement();
        assertThat(root.getLocalName()).isEqualTo("entry");
        assertThat(SafeXml.children(root, AtomEntryWriter.ATOM, "title").get(0).getTextContent())
                .isEqualTo("Quantum <dots> & \"wires\"");
        assertThat(SafeXml.children(root, TargetMetadata.DCTERMS, "creator"))
                .extracting(Element::getTextContent)
                .containsExactly("李, 伟", "Øvergård, Åse", "Smith, John & <Co>");
        assertThat(SafeXml.children(root, TargetMetadata.DCTERMS, "abstract").get(0).getTextContent())
                .isEqualTo("a < b ]]> c");
        assertThat(SafeXml.children(root, AtomEntryWriter.ATOM, "id").get(0).getTextContent()).isEqualTo("urn:uuid:slug-1");
        assertThat(SafeXml.children(root, AtomEntryWriter.ATOM, "updated").get(0).getTextContent())
                .isEqualTo("2026-11-11T00:00:00Z");
    }

    @Test
    void dropsCharactersXmlCannotCarry() {
        TargetMetadata md = new TargetMetadata(List.of(dc("title", "bad\u0000\u0007\u001Btitle￿ ok\t")));
        String xml = AtomEntryWriter.write(md, "s", Instant.EPOCH);
        Element root = SafeXml.parse(xml.getBytes(StandardCharsets.UTF_8)).getDocumentElement();
        assertThat(SafeXml.children(root, TargetMetadata.DCTERMS, "title").get(0).getTextContent())
                .isEqualTo("badtitle ok\t");
    }

    @Test
    void skipsBlankValues() {
        TargetMetadata md = new TargetMetadata(List.of(dc("title", "T"), dc("subject", "  ")));
        assertThat(AtomEntryWriter.write(md, "s", Instant.EPOCH)).doesNotContain("subject");
    }
}
