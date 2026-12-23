package org.shareok.deposit.vivo;

import java.util.List;
import java.util.Map;

/** VIVO's SPARQL APIs: SELECT rows (variable name -> value; unbound absent), and SPARQL Update. */
public interface SparqlClient {

    List<Map<String, RdfTerm>> select(String query);

    /** Runs a SPARQL Update (must name its GRAPH: VIVO refuses updates without one). */
    void update(String update);
}
