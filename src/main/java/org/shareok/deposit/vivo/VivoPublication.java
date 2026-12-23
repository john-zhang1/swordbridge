package org.shareok.deposit.vivo;

import java.util.List;
import java.util.Set;
import org.shareok.deposit.domain.PublicationRecord;

/**
 * A publication read from VIVO. {@code authors} are its foaf:Person authors, in author order, with
 * what identifies each person (for the authorship check, plan 7.4: "the user maps to a VIVO person
 * who is an author").
 */
public record VivoPublication(VivoIri uri, PublicationRecord record, List<Author> authors) {

    public VivoPublication {
        authors = List.copyOf(authors);
    }

    /**
     * A person who is an author.
     *
     * @param personUri the foaf:Person
     * @param orcid     bare ORCID iD (0000-0000-0000-0000) from vivo:orcidId, or null
     * @param emails    from the person's vCard ({@code vcard:hasEmail/vcard:email}), lower case
     */
    public record Author(String personUri, String orcid, Set<String> emails) {
        public Author {
            emails = Set.copyOf(emails);
        }
    }

    public List<String> authorPersonUris() {
        return authors.stream().map(Author::personUri).toList();
    }
}
