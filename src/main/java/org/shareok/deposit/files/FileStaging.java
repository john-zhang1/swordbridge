package org.shareok.deposit.files;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.shareok.deposit.DepositProperties;
import org.springframework.stereotype.Component;

/**
 * Holds uploaded files until their deposit is SUBMITTED. The file type is decided
 * here from the extension AND the leading bytes; the client's declared content type is ignored.
 */
@Component
public class FileStaging {

    /** Allowed extensions -> the content type sent to the repository. */
    static final Map<String, String> TYPES = Map.of(
            "pdf", "application/pdf",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "csv", "text/csv",
            "zip", "application/zip");
    private static final byte[] PDF = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ZIP = {'P', 'K', 3, 4};
    private static final int SNIFF = 8192;

    private final Path root;

    public FileStaging(DepositProperties props) throws IOException {
        this.root = props.stagingDir().toAbsolutePath().normalize();
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX file system (tests on other platforms)
        }
    }

    public record Staged(UUID fileId, String filename, String contentType, long size, String md5Hex, String storageKey) {
    }

    /**
     * Streams an upload to disk, computing size and MD5, and rejects it if it is too large, of a type
     * not on the allowlist, or its content does not match its extension.
     */
    public Staged stage(UUID depositId, String originalName, InputStream in, long maxBytes) throws IOException {
        return stage(depositId, originalName, in, maxBytes, "file is larger than the repository accepts ("
                + (maxBytes / (1024 * 1024)) + " MB)");
    }

    /** As {@link #stage(UUID, String, InputStream, long)}, with the message for a file over {@code maxBytes}. */
    public Staged stage(UUID depositId, String originalName, InputStream in, long maxBytes, String tooLarge)
            throws IOException {
        String name = sanitize(originalName);
        String ext = extension(name);
        String type = TYPES.get(ext);
        if (type == null) {
            throw new RejectedFileException("files of type ." + ext + " are not accepted (allowed: "
                    + String.join(", ", TYPES.keySet().stream().sorted().toList()) + ")");
        }
        UUID fileId = UUID.randomUUID();
        Path dir = root.resolve(depositId.toString());
        Files.createDirectories(dir);
        Path tmp = dir.resolve(fileId + ".part");
        MessageDigest md5 = md5();
        byte[] head = new byte[SNIFF];
        int headLen = 0;
        long size = 0;
        try (OutputStream out = Files.newOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                size += n;
                if (size > maxBytes) {
                    throw new RejectedFileException(tooLarge);
                }
                if (headLen < SNIFF) {
                    int take = Math.min(n, SNIFF - headLen);
                    System.arraycopy(buf, 0, head, headLen, take);
                    headLen += take;
                }
                md5.update(buf, 0, n);
                out.write(buf, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        if (size == 0) {
            Files.deleteIfExists(tmp);
            throw new RejectedFileException("file is empty");
        }
        if (!contentMatches(ext, Arrays.copyOf(head, headLen))) {
            Files.deleteIfExists(tmp);
            throw new RejectedFileException("file content does not match its ." + ext + " extension");
        }
        String key = depositId + "/" + fileId;
        Files.move(tmp, root.resolve(key), StandardCopyOption.ATOMIC_MOVE);
        return new Staged(fileId, name, type, size, HexFormat.of().formatHex(md5.digest()), key);
    }

    public Path path(String storageKey) {
        Path p = root.resolve(storageKey).normalize();
        if (!p.startsWith(root)) {
            throw new IllegalArgumentException("storage key escapes the staging root");
        }
        return p;
    }

    public void delete(String storageKey) throws IOException {
        Files.deleteIfExists(path(storageKey));
    }

    /** Removes every staged file of a deposit (after SUBMITTED or WITHDRAWN). */
    public void deleteAll(UUID depositId) throws IOException {
        Path dir = root.resolve(depositId.toString());
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.toList()) {
                Files.deleteIfExists(f);
            }
        }
        Files.deleteIfExists(dir);
    }

    /** A file in the staging area, for the retention sweep. */
    public record Entry(String storageKey, Instant modified) {
    }

    /** Deposits with a staging directory. Anything else in the staging root is left alone. */
    public List<UUID> depositDirs() throws IOException {
        List<UUID> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path p : dirs.filter(Files::isDirectory).toList()) {
                try {
                    out.add(UUID.fromString(p.getFileName().toString()));
                } catch (IllegalArgumentException notADeposit) {
                    // not ours
                }
            }
        }
        return out;
    }

    /** The files staged for a deposit (including unfinished {@code .part} uploads), with their age. */
    public List<Entry> entries(UUID depositId) throws IOException {
        Path dir = root.resolve(depositId.toString());
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                out.add(new Entry(depositId + "/" + f.getFileName(), Files.getLastModifiedTime(f).toInstant()));
            }
        }
        return out;
    }

    /** Drops any path, control characters and leading dots; keeps the name readable, max 200 chars. */
    static String sanitize(String original) {
        if (original == null) {
            throw new RejectedFileException("file has no name");
        }
        String base = original.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        StringBuilder b = new StringBuilder();
        base.codePoints().filter(cp -> cp >= 0x20 && cp != 0x7F && cp != '"').forEach(b::appendCodePoint);
        String name = b.toString().strip().replaceFirst("^\\.+", "");
        if (name.isEmpty() || !name.contains(".")) {
            throw new RejectedFileException("file name must have an extension");
        }
        if (name.length() > 200) {
            String ext = extension(name);
            name = name.substring(0, 200 - ext.length() - 1) + "." + ext;
        }
        return name;
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static boolean contentMatches(String ext, byte[] head) {
        return switch (ext) {
            case "pdf" -> startsWith(head, PDF);
            case "docx", "xlsx", "zip" -> startsWith(head, ZIP);
            case "csv" -> isUtf8Text(head);
            default -> false;
        };
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        return data.length >= prefix.length && Arrays.equals(Arrays.copyOf(data, prefix.length), prefix);
    }

    private static boolean isUtf8Text(byte[] head) {
        for (byte b : head) {
            if (b == 0) {
                return false;
            }
        }
        // Allow a multi-byte character cut off at the sniff boundary.
        int end = head.length;
        for (int i = 0; i < 3 && end > 0 && (head[end - 1] & 0x80) != 0; i++) {
            end--;
        }
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(head, 0, end));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static MessageDigest md5() {
        try {
            return MessageDigest.getInstance("MD5"); // integrity check required by SWORD, not security
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
