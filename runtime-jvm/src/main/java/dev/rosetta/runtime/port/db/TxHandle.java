package dev.rosetta.runtime.port.db;

/**
 * Linear ({@code @linear}) transaction resource handle.
 * Disposing via {@link #close()} or {@link DbPort#txRollbackQuietly(TxHandle)}
 * is idempotent after commit or rollback.
 */
public interface TxHandle extends AutoCloseable {

    String txId();

    boolean isCompleted();

    @Override
    void close();
}
