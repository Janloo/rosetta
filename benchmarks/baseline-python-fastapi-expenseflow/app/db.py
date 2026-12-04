from __future__ import annotations

import sqlite3
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

SCHEMA_PATH = Path(__file__).resolve().parent.parent / "sql" / "schema.sql"


class Database:
    def __init__(self, sqlite_path: str = ":memory:") -> None:
        self.sqlite_path = sqlite_path
        self._is_memory = sqlite_path == ":memory:"
        self._lock = threading.RLock()
        self._shared_conn: sqlite3.Connection | None = None
        schema_sql = SCHEMA_PATH.read_text(encoding="utf-8")

        if self._is_memory:
            conn = sqlite3.connect(":memory:", check_same_thread=False, isolation_level=None)
            conn.row_factory = sqlite3.Row
            conn.executescript(schema_sql)
            conn.execute("PRAGMA foreign_keys = ON;")
            self._shared_conn = conn
        else:
            db_file = Path(sqlite_path)
            db_file.parent.mkdir(parents=True, exist_ok=True)
            conn = sqlite3.connect(sqlite_path, isolation_level=None, timeout=5.0)
            try:
                conn.execute("PRAGMA journal_mode = WAL;")
                conn.execute("PRAGMA busy_timeout = 5000;")
                conn.executescript(schema_sql)
                conn.execute("PRAGMA foreign_keys = ON;")
            finally:
                conn.close()

    def _open_file_conn(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.sqlite_path, isolation_level=None, timeout=5.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys = ON;")
        conn.execute("PRAGMA busy_timeout = 5000;")
        return conn

    @contextmanager
    def read(self) -> Iterator[sqlite3.Connection]:
        if self._is_memory:
            assert self._shared_conn is not None
            with self._lock:
                yield self._shared_conn
        else:
            conn = self._open_file_conn()
            try:
                yield conn
            finally:
                conn.close()

    @contextmanager
    def write(self) -> Iterator[sqlite3.Connection]:
        if self._is_memory:
            assert self._shared_conn is not None
            with self._lock:
                self._shared_conn.execute("BEGIN IMMEDIATE;")
                try:
                    yield self._shared_conn
                    self._shared_conn.execute("COMMIT;")
                except BaseException:
                    self._shared_conn.execute("ROLLBACK;")
                    raise
        else:
            conn = self._open_file_conn()
            try:
                conn.execute("BEGIN IMMEDIATE;")
                try:
                    yield conn
                    conn.execute("COMMIT;")
                except BaseException:
                    conn.execute("ROLLBACK;")
                    raise
            finally:
                conn.close()

    def close(self) -> None:
        if self._shared_conn is not None:
            with self._lock:
                self._shared_conn.close()
                self._shared_conn = None
