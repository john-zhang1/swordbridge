package org.shareok.deposit.xml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SafeXmlTest {

    @Test
    void rejectsExternalEntity(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "TOP-SECRET");
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"" + secret.toUri() + "\">]><r>&x;</r>";
        assertThatThrownBy(() -> SafeXml.parse(xxe.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SafeXml.MalformedXmlException.class)
                .hasMessageNotContaining("TOP-SECRET");
    }

    @Test
    void rejectsEntityExpansion() {
        String bomb = "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY a \"aaaaaaaaaa\"><!ENTITY b \"&a;&a;&a;&a;\">]>"
                + "<r>&b;</r>";
        assertThatThrownBy(() -> SafeXml.parse(bomb.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SafeXml.MalformedXmlException.class);
    }

    @Test
    void parsesNamespacedXml() {
        var doc = SafeXml.parse("<a:r xmlns:a=\"urn:x\"><a:c>1</a:c></a:r>".getBytes(StandardCharsets.UTF_8));
        assertThat(SafeXml.children(doc.getDocumentElement(), "urn:x", "c")).hasSize(1);
    }
}
