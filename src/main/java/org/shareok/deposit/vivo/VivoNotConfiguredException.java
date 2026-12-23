package org.shareok.deposit.vivo;

/** A VIVO publication URI was given but no VIVO endpoint/namespace is configured. */
public class VivoNotConfiguredException extends IllegalStateException {
    public VivoNotConfiguredException() {
        super("the VIVO connector is not configured (deposit.vivo.base-url and deposit.vivo.namespace)");
    }
}
