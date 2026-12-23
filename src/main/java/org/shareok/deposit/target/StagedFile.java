package org.shareok.deposit.target;

import java.nio.file.Path;

/** A file held in staging, already checked, ready to send. */
public record StagedFile(String filename, String contentType, long sizeBytes, String md5Hex, Path path) {
}
