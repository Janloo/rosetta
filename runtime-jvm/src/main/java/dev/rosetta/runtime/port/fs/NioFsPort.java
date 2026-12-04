package dev.rosetta.runtime.port.fs;

import dev.rosetta.runtime.core.Outcome;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Objects;

/**
 * NIO atomic file writer confined to {@code rootDir} ({@code BENCH01_EXPORT_DIR}),
 * guaranteeing zero leftover {@code .tmp} files even on directory obstacles or I/O faults.
 */
public final class NioFsPort implements FsPort {

    public static final String ENV_EXPORT_DIR = "ROSETTA_EXPORT_DIR";
    public static final String LEGACY_ENV_EXPORT_DIR = "BENCH01_EXPORT_DIR";

    private final Path rootDir;

    public NioFsPort(Path rootDir) {
        Objects.requireNonNull(rootDir, "rootDir must not be null");
        this.rootDir = rootDir.toAbsolutePath().normalize();
    }

    public static NioFsPort fromEnv() {
        String raw = System.getenv(ENV_EXPORT_DIR);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(LEGACY_ENV_EXPORT_DIR);
        }
        Path dir = (raw == null || raw.isBlank()) ? Path.of("build", "rosetta-exports") : Path.of(raw);
        return new NioFsPort(dir);
    }

    public Path rootDir() {
        return rootDir;
    }

    public static boolean isSafeSimpleFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return false;
        }
        if (fileName.equals(".") || fileName.contains("..")) {
            return false;
        }
        for (int i = 0; i < fileName.length(); i++) {
            char c = fileName.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c == ':') {
                return false;
            }
        }
        return true;
    }

    @Override
    public Outcome<FsWriteResult> writeAtomic(String fileName, byte[] data) {
        if (!isSafeSimpleFileName(fileName)) {
            return ioFail(String.valueOf(fileName), "Invalid or unsafe file name", "EINVAL");
        }
        byte[] payload = data == null ? new byte[0] : data;

        final Path target;
        try {
            target = rootDir.resolve(fileName).normalize();
        } catch (InvalidPathException ex) {
            return ioFail(fileName, "Invalid file path", "EINVAL");
        }

        if (target.getParent() == null || !target.getParent().equals(rootDir) || !target.startsWith(rootDir)) {
            return ioFail(fileName, "Path escapes export root directory", "EACCES");
        }

        Path tmp = null;
        try {
            if (Files.exists(rootDir, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(rootDir)) {
                return ioFail(fileName, "Export root must not be a symbolic link", "ELOOP");
            }
            Files.createDirectories(rootDir);

            if (Files.isSymbolicLink(target)) {
                return ioFail(fileName, "Target must not be a symbolic link", "ELOOP");
            }

            tmp = Files.createTempFile(rootDir, ".rosetta-", ".tmp");
            try (FileChannel channel = FileChannel.open(
                    tmp,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING
            )) {
                ByteBuffer buf = ByteBuffer.wrap(payload);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }

            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new DirectoryNotEmptyException(fileName);
            }

            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
                    throw ex;
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }

            return Outcome.ok(new FsWriteResult(fileName, payload.length));
        } catch (IOException | SecurityException ex) {
            return ioFail(fileName, classifyReason(ex), classifyErrno(ex));
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of temp file
                }
            }
        }
    }

    private static Outcome<FsWriteResult> ioFail(String fileName, String reason, String errno) {
        return Outcome.err(
                "IoFail",
                Map.of("fileName", fileName, "reason", reason, "errno", errno),
                Map.of("port", "Fs", "op", "writeAtomic", "file", fileName, "errno", errno)
        );
    }

    private static String classifyReason(Exception ex) {
        if (ex instanceof DirectoryNotEmptyException || ex instanceof FileAlreadyExistsException) {
            return "Target path obstacle prevents atomic move";
        }
        if (ex instanceof AccessDeniedException || ex instanceof SecurityException) {
            return "Filesystem permission denied";
        }
        if (ex instanceof NoSuchFileException) {
            return "Export directory does not exist";
        }
        return "Atomic filesystem write failed";
    }

    private static String classifyErrno(Exception ex) {
        if (ex instanceof DirectoryNotEmptyException) {
            return "EISDIR";
        }
        if (ex instanceof AccessDeniedException || ex instanceof SecurityException) {
            return "EACCES";
        }
        if (ex instanceof NoSuchFileException) {
            return "ENOENT";
        }
        if (ex instanceof FileAlreadyExistsException) {
            return "EEXIST";
        }
        return "EIO";
    }
}
