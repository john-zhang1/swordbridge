package org.shareok.deposit.web;

import java.util.List;
import java.util.Optional;

/**
 * Licence choices offered in the wizard. {@code label} goes to dc.rights. PROPOSAL: confirm the list
 * and wording with the repository manager ("rights attestation wording").
 */
public record Licence(String id, String label, String uri, String hint) {

    public static final List<Licence> OPTIONS = List.of(
            new Licence("cc-by", "CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/",
                    "Anyone may share and adapt the work, with credit to you."),
            new Licence("cc-by-nc", "CC BY-NC 4.0", "https://creativecommons.org/licenses/by-nc/4.0/",
                    "As CC BY, but not for commercial purposes."),
            new Licence("cc0", "CC0 1.0", "https://creativecommons.org/publicdomain/zero/1.0/",
                    "Dedicated to the public domain; no conditions."),
            new Licence("in-copyright", "In Copyright", "http://rightsstatements.org/vocab/InC/1.0/",
                    "All rights reserved. Use this if the publisher holds the copyright."));

    public static Optional<Licence> byId(String id) {
        return OPTIONS.stream().filter(l -> l.id().equals(id)).findFirst();
    }

    public static Optional<Licence> byLabel(String label) {
        return OPTIONS.stream().filter(l -> l.label().equals(label)).findFirst();
    }
}
