package dev.rosetta.runtime.port.db;

import dev.rosetta.runtime.core.Outcome;
import dev.rosetta.runtime.core.PageResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Relational persistence capability port supporting explicit transactions,
 * optimistic locking, deterministic pagination, relational joins/links,
 * and normalized SQLSTATE error unions.
 */
public interface DbPort extends AutoCloseable {

    Outcome<TxHandle> txBegin();

    Outcome<Boolean> txCommit(TxHandle tx);

    void txRollbackQuietly(TxHandle tx);

    default void txRollbackQuietly(Object txOrNull) {
        if (txOrNull instanceof TxHandle tx) {
            txRollbackQuietly(tx);
        }
    }

    Outcome<Map<String, Object>> insert(Object txOrNull, String table, Map<String, Object> row);

    Outcome<Map<String, Object>> getById(Object txOrNull, String table, UUID id, boolean forUpdate);

    Outcome<Map<String, Object>> getBy(Object txOrNull, String table, String column, Object value);

    Outcome<PageResult<Map<String, Object>>> queryPage(
            String table,
            Map<String, Object> eqFilters,
            String orderByClause,
            int page,
            int size
    );

    Outcome<List<Map<String, Object>>> queryList(
            Object txOrNull,
            String table,
            Map<String, Object> eqFilters,
            String orderByClause
    );

    Outcome<Map<String, Object>> updateOptimistic(
            Object txOrNull,
            String table,
            UUID id,
            int expectedVersion,
            Map<String, Object> updatedColumns
    );

    Outcome<Map<String, Object>> updateBy(
            Object txOrNull,
            String table,
            UUID id,
            Map<String, Object> updatedColumns
    );

    Outcome<Boolean> deleteById(Object txOrNull, String table, UUID id);

    default Outcome<Boolean> deleteById(String table, UUID id) {
        return deleteById(null, table, id);
    }

    Outcome<Integer> deleteBy(Object txOrNull, String table, Map<String, Object> eqFilters);

    Outcome<Boolean> link(
            Object txOrNull,
            String joinTable,
            String leftCol,
            Object leftVal,
            String rightCol,
            Object rightVal
    );

    Outcome<Boolean> unlink(
            Object txOrNull,
            String joinTable,
            String leftCol,
            Object leftVal,
            String rightCol,
            Object rightVal
    );

    Outcome<Boolean> exists(Object txOrNull, String table, Map<String, Object> eqFilters);

    Outcome<Integer> count(Object txOrNull, String table, Map<String, Object> eqFilters);

    default Outcome<Integer> sumInt(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
        return Outcome.ok(0);
    }

    default Outcome<java.math.BigDecimal> sumDec(Object txOrNull, String table, String column, Map<String, Object> eqFilters) {
        return Outcome.ok(java.math.BigDecimal.ZERO);
    }

    default Outcome<Map<String, Object>> upsert(
            Object txOrNull,
            String table,
            String conflictColumn,
            Map<String, Object> row
    ) {
        Outcome<Map<String, Object>> inserted = insert(txOrNull, table, row);
        if (inserted.isOk()) {
            return inserted;
        }
        if (inserted instanceof Outcome.Err<Map<String, Object>> err && "Unique".equals(err.variant())) {
            Object keyVal = row.get(conflictColumn);
            if (keyVal != null) {
                return getBy(txOrNull, table, conflictColumn, keyVal);
            }
        }
        return inserted;
    }

    Outcome<List<String>> distinctStrings(String table, String column);

    @Override
    default void close() {
    }
}
