package dev.rosetta.runtime.port.mem;

import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.port.fs.FsPort;
import dev.rosetta.runtime.port.fs.FsWriteResult;
import dev.rosetta.runtime.port.fs.NioFsPort;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure in-memory atomic filesystem port ({@code MemFs}) supporting directory-obstacle
 * simulation and deterministic fault injection with zero carrier-thread pinning.
 */
public final class MemFsPort implements FsPort {

    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final Set<String> directoryObstacles = new LinkedHashSet<>();
    private boolean failAllWrites;

    @Override
    public Outcome<FsWriteResult> writeAtomic(String fileName, byte[] data) {
        if (!NioFsPort.isSafeSimpleFileName(fileName)) {
            return Outcome.err(
                    "IoFail",
                    Map.of("fileName", String.valueOf(fileName), "reason", "Invalid or unsafe file name", "errno", "EINVAL"),
                    Map.of("port", "Fs", "op", "writeAtomic", "file", String.valueOf(fileName), "errno", "EINVAL")
            );
        }
        byte[] copy = data == null ? new byte[0] : Arrays.copyOf(data, data.length);
        lock.lock();
        try {
            if (failAllWrites) {
                return Outcome.err(
                        "IoFail",
                        Map.of("fileName", fileName, "reason", "Injected filesystem write failure", "errno", "EIO"),
                        Map.of("port", "Fs", "op", "writeAtomic", "file", fileName, "errno", "EIO")
                );
            }
            if (directoryObstacles.contains(fileName)) {
                return Outcome.err(
                        "IoFail",
                        Map.of("fileName", fileName, "reason", "Target path obstacle prevents atomic move", "errno", "EISDIR"),
                        Map.of("port", "Fs", "op", "writeAtomic", "file", fileName, "errno", "EISDIR")
                );
            }
            files.put(fileName, copy);
            return Outcome.ok(new FsWriteResult(fileName, copy.length));
        } finally {
            lock.unlock();
        }
    }

    public void addDirectoryObstacle(String pathOrFileName) {
        lock.lock();
        try {
            int slash = pathOrFileName.indexOf('/');
            int backslash = pathOrFileName.indexOf('\\');
            int sep = (slash >= 0 && backslash >= 0) ? Math.min(slash, backslash) : Math.max(slash, backslash);
            String dirName = sep > 0 ? pathOrFileName.substring(0, sep) : pathOrFileName;
            directoryObstacles.add(dirName);
            files.remove(dirName);
        } finally {
            lock.unlock();
        }
    }

    public void removeDirectoryObstacle(String fileName) {
        lock.lock();
        try {
            directoryObstacles.remove(fileName);
        } finally {
            lock.unlock();
        }
    }

    public void setFailAllWrites(boolean failAllWrites) {
        lock.lock();
        try {
            this.failAllWrites = failAllWrites;
        } finally {
            lock.unlock();
        }
    }

    public Optional<byte[]> readFile(String fileName) {
        lock.lock();
        try {
            byte[] found = files.get(fileName);
            return found == null ? Optional.empty() : Optional.of(Arrays.copyOf(found, found.length));
        } finally {
            lock.unlock();
        }
    }

    public Optional<String> readFileUtf8(String fileName) {
        return readFile(fileName).map(b -> new String(b, StandardCharsets.UTF_8));
    }

    public Set<String> listFiles() {
        lock.lock();
        try {
            return Collections.unmodifiableSet(new LinkedHashSet<>(files.keySet()));
        } finally {
            lock.unlock();
        }
    }
}
