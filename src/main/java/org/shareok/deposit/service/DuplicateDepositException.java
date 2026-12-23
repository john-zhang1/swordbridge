package org.shareok.deposit.service;

import java.util.List;
import org.shareok.deposit.target.DoiLookup.ExistingItem;

/**
 * The work is already deposited: another active deposit in this service holds the publication or
 * DOI, or the repository already has an item with the DOI ({@link #existing()} then lists it, so
 * the user can be pointed at it).
 */
public class DuplicateDepositException extends RuntimeException {

    private final List<ExistingItem> existing;

    public DuplicateDepositException(String message) {
        this(message, List.of());
    }

    public DuplicateDepositException(String message, List<ExistingItem> existing) {
        super(message);
        this.existing = List.copyOf(existing);
    }

    public List<ExistingItem> existing() {
        return existing;
    }
}
