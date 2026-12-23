package org.shareok.deposit.crosswalk;

import org.shareok.deposit.domain.PublicationRecord;
import org.shareok.deposit.target.TargetMetadata;

/** Maps the source-neutral record into one target's metadata vocabulary. */
public interface MetadataCrosswalk {

    TargetMetadata map(PublicationRecord record);
}
