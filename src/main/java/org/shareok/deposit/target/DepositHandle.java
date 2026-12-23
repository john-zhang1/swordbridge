package org.shareok.deposit.target;

import java.net.URI;

/** The IRIs from a SWORD deposit receipt; persisted before the next step starts. */
public record DepositHandle(URI editIri, URI editMediaIri, URI statementIri) {
}
