package org.shareok.deposit.xml;

import java.io.StringWriter;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import org.shareok.deposit.target.TargetMetadata;

/**
 * Builds the SWORD v2 Atom entry with an XML library, never by string templating,
 * so every value is escaped. Characters XML 1.0 cannot carry at all (most C0 controls, lone
 * surrogates, U+FFFE/U+FFFF) are removed first: escaping cannot make them legal, and one stray
 * control character copied from VIVO would otherwise make DSpace reject the whole entry.
 */
public final class AtomEntryWriter {

    public static final String ATOM = "http://www.w3.org/2005/Atom";

    private AtomEntryWriter() {
    }

    public static String write(TargetMetadata metadata, String slug, Instant updated) {
        String title = metadata.first("title");
        if (title == null) {
            throw new IllegalArgumentException("Atom entry needs a title");
        }
        StringWriter out = new StringWriter();
        try {
            XMLStreamWriter w = XMLOutputFactory.newDefaultFactory().createXMLStreamWriter(out);
            w.setDefaultNamespace(ATOM);
            w.setPrefix("dcterms", TargetMetadata.DCTERMS);
            w.writeStartElement(ATOM, "entry");
            w.writeDefaultNamespace(ATOM);
            w.writeNamespace("dcterms", TargetMetadata.DCTERMS);
            element(w, ATOM, "title", title);
            element(w, ATOM, "id", "urn:uuid:" + slug);
            element(w, ATOM, "updated", updated.truncatedTo(ChronoUnit.SECONDS).toString());
            String firstAuthor = metadata.first("creator");
            if (firstAuthor != null) {
                w.writeStartElement(ATOM, "author");
                element(w, ATOM, "name", firstAuthor);
                w.writeEndElement();
            }
            for (TargetMetadata.Field f : metadata.fields()) {
                if (f.value() == null || f.value().isBlank()) {
                    continue;
                }
                element(w, f.namespace(), f.term(), f.value());
            }
            w.writeEndElement();
            w.writeEndDocument();
            w.close();
        } catch (XMLStreamException e) {
            throw new IllegalStateException("could not build Atom entry", e);
        }
        return out.toString();
    }

    private static void element(XMLStreamWriter w, String ns, String local, String text) throws XMLStreamException {
        w.writeStartElement(ns, local);
        w.writeCharacters(xmlSafe(text));
        w.writeEndElement();
    }

    /** Drops code points that are not allowed anywhere in an XML 1.0 document. */
    public static String xmlSafe(String s) {
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            boolean ok = cp == 0x9 || cp == 0xA || cp == 0xD
                    || (cp >= 0x20 && cp <= 0xD7FF)
                    || (cp >= 0xE000 && cp <= 0xFFFD)
                    || (cp >= 0x10000 && cp <= 0x10FFFF);
            if (ok) {
                b.appendCodePoint(cp);
            }
        });
        return b.toString();
    }
}
