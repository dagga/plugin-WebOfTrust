# Crash tests of the database

These programs check that `H2Database` keeps what was committed, completely, and nothing else, if the node is killed, if the power
fails or if the disk is full. They use the persistent classes of WebOfTrust and transactions like the import of a trust list.
Repeat them after changing the version or the settings of H2, `SafeFilePath`, `FileCompactor`, `InterruptedCommit` or
`DatabaseMigration`.

	tools/database-crash-tests/run.sh [TEST] [SECONDS] [IDENTITIES,TRUSTS,CHANGES]

Without arguments, each test runs for a minute. It ends with a line which contains the number of failures and of `ANOMALIES`, which
must be 0, and the exit code is 1 otherwise. The files of an anomaly are kept in `build/database-crash-tests/`.

| Test | What it does |
| --- | --- |
| `kill` | Kills processes with SIGKILL while they write, open or close a database. Up to 25 times in a row, without closing it. Meanwhile, another thread reads snapshots. |
| `kill-simulated` | Records all writes of a process, then creates the files as they were at chosen moments of it. Unlike `kill` this also hits moments which are very short, such as the renaming of a file. The next recording begins with the files of one of these failures. |
| `kill-copy` | Kills `DatabaseMigration` while it copies a db4o database. |
| `power` | Like `kill-simulated`, but of the writes after the last `fsync()` only a random part is on the disk. |
| `power-copy` | The same for `DatabaseMigration`. |
| `disk-full` | Simulates a full disk at random moments. Afterwards the same `H2Database` must continue to work. |

`CHANGES` is the number of Trusts which a transaction changes. "interrupted commits which were undone" must be larger than 0 for at
least one size, otherwise the transactions are too small to test `InterruptedCommit`. Try `2000,20000,4000`. An import into a
database of the real size is `21000,370000,300`, for which `TRANSACTIONS=9` is enough.

Environment variables:

- `FRED_LIB_DIR`: The directory with the JARs of fred. The default is `../fred/build/output`.
- `TRANSACTIONS`: How many are recorded at once by `kill-simulated` and `power`. The default is 60.
- `MOMENT`: Only simulates failures at this moment, for example `COMMIT`. The others are in `PowerFailureRecorder`.
- `PROCESSES`: How many are killed at the same time by `kill`. The default is 3.
- `SEED`: Repeats the random choices of a previous run of the simulations.
- `SKIP_BUILD=1`: Uses what the last run has compiled.

## Requirements

Linux, gcc and about 5 GB of disk space, for the real size. `filelog.c` is loaded into the processes (`LD_PRELOAD`) to record their
writes and to simulate the full disk, so nothing else is affected by it. Only processes which were started by the test are killed.

## Limits

- The simulated disk writes blocks of 4 KiB completely or not at all, and in any order until `fsync()`. It keeps the order of creating,
  renaming and deleting files, and `fsync()` of any file or directory also makes the earlier ones of these durable, like the
  journals of usual file systems. Disks which ignore `fsync()`, or which damage other blocks, are not simulated.
- `kill` ignores `fsync()` to be faster. The operating system continues to run, so this makes no difference for it.

## h2-bug

`h2-bug/InterruptedCommit.java` shows without WebOfTrust why `InterruptedCommit` is needed. The comment in the file explains how to
start it.
