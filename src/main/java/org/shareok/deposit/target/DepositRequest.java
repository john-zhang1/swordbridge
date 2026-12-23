package org.shareok.deposit.target;

import java.net.URI;

/**
 * Create-deposit call. {@code slug} is the service's own deposit id: DSpace stores it in
 * dc.identifier.slug, which lets an unknown outcome be reconciled later. {@code onBehalfOf} is the
 * depositor's repository login (DSpace: email or netid), or null to deposit as the service account.
 */
public record DepositRequest(URI collection, TargetMetadata metadata, String slug, String onBehalfOf) {
}
