# OwnIdentity lifecycle (T5): expected differences on the IdentityFetcher rewrite branch

Golden files in this directory are produced by
`test/plugins/WebOfTrust/tnr/OwnIdentityLifecycleCharacterizationTest.java` on branch `next`.
On branch `issue-0003816-IdentityFetcher-rewrite` the following differences are expected and
intended. They come from reading the rewrite's `WebOfTrust.deleteOwnIdentity()` (~5334),
`WebOfTrust.restoreOwnIdentityWithoutCommit()` (~5543), `XMLTransformer.importIdentity()` and its
`WoTTest` (`testRestoreOwnIdentity_*`, `testDeleteOwnIdentity_*`), not from running the tests
there. Review each difference when the test is run on the rewrite, then record the result here.

## Format of the golden files

Per step: the `CanonicalDump` (identities, trusts, scores), then the dates as relations to the
state before the step:

- `epoch`: `Date(0)`, i.e. never,
- `unchanged`: equal to the value of the same field of the same object (same ID, even if the
  class changed between `OwnIdentity` and `Identity`) before the step,
- `new`: set during the step,
- `=previous.FIELD`: equal to another field of the object before the step,
- `old`: before the step, no relation found.

Then the IdentityFetcher commands stored per identity (the unit test IdentityFetcher never
processes them, so they accumulate), the amount of introduction puzzles, and the messages logged
at level ERROR during the step (seed identity errors excluded).

## Behaviour of `next` pinned here (Mantis 6466: dates not preserved)

- `deleteOwnIdentity()` creates a new `Identity`: `added` and `lastChanged` are `new`, i.e. reset
  to the time of the deletion. `lastFetched` is copied only if the FetchState is `Fetched`,
  otherwise it becomes `epoch` (see `restore-of-existing-non-own-identity.txt` step 4: the
  restored, not yet fetched B loses the `lastFetched` date of its fetched edition 4).
- An `OwnIdentity` whose edition was inserted has FetchState `Fetched` but `lastFetched=epoch`
  (`OwnIdentity.setEdition()` sets `Fetched` without a date); deletion copies that.
- `deleteOwnIdentity()` loses the `latestEditionHint` if it is higher than the edition: hint 7
  received from S becomes 5 (`full-lifecycle-*.txt` step 6).
- `restoreOwnIdentity()` resets `added` and `lastChanged` of an existing non-own identity to the
  time of the restore; `lastFetched` is preserved; `lastInserted` is `new`.
- All received and given `Trust`s of the converted identity and the `Score`s about it are
  re-created: their `created` and `lastChanged` dates are `new`.
- The re-created given trusts get the current edition of the converted identity as
  `trusterEdition` (e.g. 0 -> 5 on delete, 4 -> 10 on restore with edition 10).
- Deleting a restored identity whose edition was never fetched keeps that edition as raw
  edition (`restore-unknown-then-delete.txt`, `delete-of-unfetched-restore.txt` step 8: edition
  9 `NotFetched`), so restoring again with a lower edition keeps the unfetchable 9 (step 9).

## Expected differences on the rewrite

1. **Dates preserved** (6466): `deleteOwnIdentity()` and `restoreOwnIdentity()` call
   `setCreationDate(old)` and `forceSetLastChangeDate(old)` / `onFetched(..., oldLastFetched)`:
   expect `added=unchanged` and `lastChanged=unchanged` instead of `new` in every delete and
   restore step of an existing identity, and `lastFetched=unchanged` after deleting a `Fetched`
   identity. `lastInserted=new` on restore stays.
2. **Delete of an unfetched restore restarts at edition 0** with the restore edition kept as
   hint: `delete-of-unfetched-restore.txt` step 8 expects `rawEdition=0` (next edition to fetch
   0) and `latestEditionHint=9`; step 9 then restores with edition 3, not 9.
   `restore-unknown-then-delete.txt` step 2: `rawEdition=0 latestEditionHint=5`.
   `restore-of-existing-non-own-identity.txt` step 4 likewise.
3. **`latestEditionHint` copied on delete** (`forceSetNewEditionHint(old hint)`): step 6 of the
   full lifecycle keeps the hint (if the rewrite still stores it, see 4).
4. **Edition hints from trust lists no longer update `Identity.latestEditionHint`**: they are
   stored as `EditionHint` objects. Expect O's `latestEditionHint=0` instead of 7 after S's
   trust list (step 3), and B / O hints unchanged by imported trust lists. Newly created
   trustees (M1, M2) still get the hint from their URI in the `Identity` constructor.
5. **Raw edition and FetchState**: the rewrite's `importIdentity()` drops editions
   `<= getLastFetchedEdition()` and its restore uses `max(uri edition, getLastFetchedEdition())`
   instead of the raw edition. Expect differences in `rawEdition` / `fetchState` where a
   `NotFetched` raw edition is involved (restore of a deleted unfetched identity).
6. **IdentityFetcher commands**: the rewrite stores `storePreDeleteOwnIdentityCommand` /
   `storePreRestoreOwnIdentityCommand` and passes edition hints to the
   `IdentityDownloaderController` instead of `UpdateEditionHintCommand`s. The
   `# IdentityFetcher commands` sections will differ (no `UpdateEditionHintCommand`, maybe no
   commands at all if the legacy fetcher is disabled); the downloader's commands are not dumped.
7. **`trusterEdition`** of re-created trusts: the rewrite passes an edition hint to
   `setTrustWithoutCommit()`; check whether the "stale trusts survive" behaviour of
   `restore-of-existing-non-own-identity.txt` step 6 (B -> M2 and B -> O still present after
   B's own edition 10 only contains B -> S) still happens.
8. **Unchanged (Mantis 6475)**: `OwnIdentity.markForRefetch()` still logs
   `markForRefetch() should not be used upon OwnIdentity` on the rewrite (OwnIdentity.java:259),
   so the `# Logged errors` lines are expected to stay, unless the Score computation changed.
9. **Compat**: `Compat.simulateInsert()` uses `OwnIdentity.onInserted(long)` on the rewrite
   instead of `setEdition(long)` + `updateLastInsertDate()`.
