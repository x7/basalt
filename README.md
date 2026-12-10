# Basalt

A relational database written from scratch in Java that speaks the PostgreSQL wire protocol. Point `psql`, `pgbench`, JDBC or any Postgres driver at it and it behaves like a (small) Postgres.

No dependencies at runtime. One jar, one data directory.

```
$ java -jar target/basalt.jar --data ./data --port 5433
basalt 0.1.0 listening on 127.0.0.1:5433 (data: ./data)

$ psql -h 127.0.0.1 -p 5433 -U postgres
postgres=> create table users (id int primary key, name text not null);
postgres=> insert into users select g, 'user ' || g from generate_series(1, 100000) g;
INSERT 0 100000
postgres=> explain select * from users where id = 42;
              QUERY PLAN
--------------------------------------
 Index Scan using users_pkey on users
   Index Cond: (id = 42)
```

## Performance

`pgbench` scale 10 (1M accounts), fsync on, both servers on the same tmpfs, i5-12400F (6C/12T). Postgres 17 with `shared_buffers=1GB`.

| workload | clients | Basalt | Postgres 17 |
|---|---:|---:|---:|
| TPC-B (read/write) | 1 | 5,850 tps | 5,950 tps |
| TPC-B (read/write) | 8 | 22,000 tps | 22,900 tps |
| TPC-B (read/write) | 32 | 33,500 tps | 26,600 tps |
| TPC-B (read/write) | 64 | 33,500 tps | 22,000 tps |
| select-only, simple protocol | 32 | 320,000 tps | 235,000 tps |
| select-only, prepared | 32 | 366,000 tps | 343,000 tps |

After every run the TPC-B balance invariant (accounts = tellers = branches = history) is checked and holds.

On a real disk (ext4, fsync on, scale 5) the two are level: Basalt 750 / 2,035 tps vs Postgres 663 / 2,058 tps at 1 / 32 clients. A 10-minute run at a fixed 8,000 tps completed 4.8M transactions with zero failures. The data directory went from 132 MB to 507 MB, and 289 MB of that is the 4.8M new history rows. The updated tables stay flat because old row versions are reclaimed.

Treat these as rough numbers. Postgres does far more work per transaction: it has full lock management, a cost-based planner, statistics and extensions. Basalt skips a lot of that, which is part of why it is fast.

## How it works

- **Storage:** 8 KB slotted heap pages and B+tree indexes with memcomparable keys, held in an off-heap buffer pool (`MemorySegment`) with clock eviction.
- **Durability:** a write-ahead log with group commit, in preallocated files, so a commit's fdatasync doesn't also have to journal a file-size change. Checkpoints go through a doublewrite file plus an atomic control file, and recovery replays the log from the last checkpoint. Transactions still running at a crash are rolled back, including ones that straddle a checkpoint. When the cache fills with changed pages, a checkpoint runs early, so transactions and index builds can be far larger than `--cache`.
- **MVCC:** snapshot isolation using xmin/xmax tuple headers. Readers never block writers, and writers never block readers.
- **Concurrency:** writers lock rows with a CAS on `xmax`. Conflicting writers wait on the holder's transaction, and deadlocks are detected through a wait-for graph (`40P01`).
  - Under READ COMMITTED, a write that hits a concurrently updated row follows the version chain and re-checks the `WHERE` clause, like Postgres does.
  - Under REPEATABLE READ the same situation raises `40001`.
- **Unique constraints:** checked under striped key locks. A racing insert of the same key waits for the other transaction to finish, then re-checks.
- **HOT-style updates:** an update that changes no indexed column writes a heap-only version on the same page, chained from the previous one, and touches no index. Readers prune dead chain prefixes as they go.
- **Space reuse:**
  - When a page fills up, versions that no running transaction can see are removed. The page is compacted, and freed slots are reused once every reader that could still hold a pointer to them has finished.
  - Pages with deletes or updates are queued, and inserts fill those pages before the file grows.
  - `VACUUM`, and an autovacuum thread that runs once a table builds up dead rows, also remove index entries that point at dead rows and free those slots.
- **Executor:** a Volcano-style operator tree.
  - Scans: seq scan, index scan (equality prefix plus range).
  - Joins: hash join and nested loop, including outer joins.
  - Other operators: sort with top-N, hash aggregate, union/intersect/except, plus correlated and hashed `IN` subqueries.
- **Wire protocol:** protocol v3 with both the simple and extended (prepared statement) flows, text and binary formats, portal suspension and `COPY FROM STDIN` (text, CSV and binary). Each connection runs on its own virtual thread.

## SQL support

- **DDL:** `CREATE` / `DROP` / `ALTER TABLE`, `CREATE INDEX`, primary keys, unique constraints, `NOT NULL`, defaults, identity and serial columns, `TRUNCATE`.
- **DML:** `INSERT ... SELECT`, multi-row `VALUES`, `ON CONFLICT DO NOTHING / DO UPDATE`, `RETURNING`, and `UPDATE` / `DELETE` with arbitrary predicates.
- **Queries:**
  - Joins (inner, left, right, full, cross, `USING`, `NATURAL`), subqueries in `FROM` / `WHERE` / select list, `EXISTS`, `IN`, `GROUP BY` / `HAVING`, `DISTINCT`, `ORDER BY` / `LIMIT` / `OFFSET`, set operations, non-recursive `WITH`, `generate_series`.
  - Aggregates: `count`, `sum`, `avg`, `min`, `max`, `bool_and/or`, `string_agg`, with `DISTINCT`, `ORDER BY` and `FILTER (WHERE ...)`.
- **Types:** `int2/4/8`, `numeric(p,s)`, `float4/8`, `text`, `varchar(n)`, `char(n)`, `bool`, `bytea`, `date`, `timestamp`, `timestamptz`, `uuid`.
- **Functions:** around 100 string, math and date/time functions, including `extract`.
- **Transactions:** `BEGIN` / `COMMIT` / `ROLLBACK`, READ COMMITTED and REPEATABLE READ.
- **Maintenance:** `VACUUM [table, ...]`.
- **Introspection:** the common `pg_catalog` and `information_schema` views (`pg_tables`, `pg_class`, `pg_attribute`, `pg_index`, `information_schema.columns`, ...). psql's `\d` family isn't supported yet.
- **EXPLAIN / EXPLAIN ANALYZE:** Postgres-style plan output.

**Known weak spots:**
- Checkpoints pause writers while dirty pages are written out. Under sustained load this shows up as occasional latency spikes (stddev around 40 ms at 8,000 tps).
- Index pages are never merged or returned, so an index stays at its largest size even after `VACUUM` empties it. The free space is reused by later inserts into the same key ranges.
- Each heap page keeps its slot array. A slot whose row died stays allocated until `VACUUM` removes the index entries pointing at it, so each costs 4 bytes in the meantime.

**Not supported (yet):** window functions, `WITH RECURSIVE`, savepoints, `interval`, arrays, JSON, views, foreign keys, triggers, auth and TLS.

## Building

Needs JDK 25 and Maven.

```
mvn package
java -jar target/basalt.jar --data ./data
```

| flag | default |
|---|---|
| `--data`, `-D` | required |
| `--host` | `127.0.0.1` |
| `--port`, `-p` | `5433` |
| `--cache` | `1g` |
| `--fsync` | `on` |

## Testing

- `mvn test` runs:
  - the storage tests;
  - the JDBC concurrency suite: lost updates, unique races, upsert races, deadlocks and repeatable-read conflicts;
  - crash recovery tests;
  - space tests, which check that the heap and index stop growing under repeated full-table updates and that deleted space is reused.
- Real-process tests, run by hand:
  - `kill -9` during pgbench load, on a real disk with fsync on, at 256 MB and 16 MB cache sizes.
    - Alongside pgbench, a churn table has an indexed column updated across the whole table at once, with `VACUUM` running in a loop.
    - After restart, the balances must still match, primary keys must be unique, and every acknowledged commit must be present.
    - Every churn row must hold the same value, and an index lookup must find all of them.
  - Concurrent upserts on 10 keys from 8 connections, 1,500 rounds, checked for lost increments and duplicate keys.
  - DDL loops (create and drop indexes, add and drop columns, truncate) running alongside pgbench.
  - Drivers: psycopg 3 (text and binary), psycopg2, asyncpg (including binary `COPY`), node-postgres and postgres.js, plus pgjdbc.
- `tools/difftest.py` runs every file in `src/test/resources/sql` against a real Postgres and against Basalt through `psql`, then diffs the output byte for byte, including column names, error codes and notices.

```
python3 tools/difftest.py          # expects Postgres on 5498 and Basalt on 5499
```
