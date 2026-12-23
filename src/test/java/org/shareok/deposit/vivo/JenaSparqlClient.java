package org.shareok.deposit.vivo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.query.QueryExecution;
import org.apache.jena.query.QueryExecutionFactory;
import org.apache.jena.query.ResultSetFormatter;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;

/**
 * Runs the connector's real queries against an in-memory model, then round-trips the results
 * through standard SPARQL JSON and the production parser ({@link VivoSparqlClient#parse}).
 */
public class JenaSparqlClient implements SparqlClient {

    public final Model model = ModelFactory.createDefaultModel();
    public final List<String> queries = new ArrayList<>();
    public final List<String> updates = new ArrayList<>();
    /** Set to make the next update fail as VIVO being down would. */
    public volatile boolean failNextUpdate;
    // VIVO's content graph and the default graph are the same model here, so a GRAPH <kb-2> insert
    // is visible to later queries, as it is in VIVO.
    private final Dataset dataset = DatasetFactory.create(model);
    private final VivoSparqlClient parser = new VivoSparqlClient(
            new VivoProperties(java.net.URI.create("http://unused/"), null, null, null), ref -> null,
            java.net.http.HttpClient.newHttpClient(), new ObjectMapper());

    public JenaSparqlClient(String classpathTurtle) {
        try (InputStream in = getClass().getResourceAsStream(classpathTurtle)) {
            RDFDataMgr.read(model, in, Lang.TURTLE);
            dataset.addNamedModel("http://vitro.mannlib.cornell.edu/default/vitro-kb-2", model);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void update(String update) {
        updates.add(update);
        if (failNextUpdate) {
            failNextUpdate = false;
            throw new VivoReadException(org.shareok.deposit.target.ErrorClass.RETRYABLE, 503, "scripted VIVO outage", null);
        }
        org.apache.jena.update.UpdateAction.parseExecute(update, dataset);
    }

    @Override
    public List<Map<String, RdfTerm>> select(String query) {
        queries.add(query);
        try (QueryExecution qe = QueryExecutionFactory.create(query, model)) {
            ByteArrayOutputStream json = new ByteArrayOutputStream();
            ResultSetFormatter.outputAsJSON(json, qe.execSelect());
            return parser.parse(json.toByteArray());
        }
    }
}
