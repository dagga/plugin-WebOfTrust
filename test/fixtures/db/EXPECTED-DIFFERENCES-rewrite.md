# DatabaseUpgradeFromFormat7Test on the IdentityFetcher rewrite branch

Branch `issue-0003816-IdentityFetcher-rewrite` changes the database format from 7 to 8. Users
have format 7 databases created by build0021, so the upgrade 7 → 8 is the main risk of merging
the rewrite. This test is the check for it.

On `next` the test could open the fixtures with `new WebOfTrust(path)`. Both `next` and the
fixtures use format 7, so this only checked that the current code can open release databases
without changing them.

## How the test runs on the rewrite ("variant A")

- `WebOfTrust.DATABASE_FORMAT_VERSION` is 8.
- The unit test constructor `WebOfTrust(String databaseFilename)` does not upgrade: it refuses
  a database of an older format before changing anything (`openDatabase(file, false)`).
  `Db4oDatabaseUpgrade` needs `mPuzzleStore`, `mFetcher` and `mSubscriptionManager`, which only
  `runPlugin()` creates in the right order. Changing the unit test constructor to upgrade
  ("variant B") was not done, it would be a production change made only for the tests.
- So the test loads WoT into a node as a real plugin, with a copy of the fixture as its
  database: `DatabaseUpgradeFromFormat7Test extends AbstractDatabaseFileNodeTest`, which runs
  one node, copies the fixture to `node.getUserDir()/WebOfTrust/WebOfTrust.db4o` and then loads
  the plugin with `startPluginFile()`. This tests exactly what users will run.
- `runPlugin()` does more than the unit test constructor, the test allows for it:
  - `Db4oDatabaseFile` copies the database to `WebOfTrust.db4o.backup-format7` before the
    upgrade. `DatabaseFormat7SafetyTest` checks the backup (byte-identical to the fixture, never
    overwritten, refusal without any change if it cannot be written).
  - `createSeedIdentities()` adds the seed identities, and the OwnIdentity G created by
    `mutate()` trusts them. The dumps leave out every line which mentions a seed (identities,
    trusts, scores), and the section counts are recomputed. `SeedIdentitiesTest` covers the
    seeds.
  - The test terminates the IdentityInserter, IntroductionServer and IntroductionClient right
    after loading: they change the database on their own, e.g. `createOwnIdentity()` triggers
    the IntroductionClient, which deletes puzzles. The IdentityDownloaders keep running, so the
    check of their state by the Score computation sees their real state (terminating them
    aborts their downloads, which the check of the code of issue 2C reports as errors). They
    cannot download anything: the node is started (otherwise its shutdown hook waits 100 s per
    node for the jobs which loading WoT queued) but not connected to any peer.
  - The test records the ERRORs logged by WoT and the IdentityDownloaders and asserts there are
    none, except after `mutate()` for errors about the seeds: creating G, which trusts the
    seeds, logs "Correcting wrong IdentityFetcher shouldFetch state" for each seed with
    `getShouldFetchState()`, which is unrelated to the upgrade. With the `selfTest()` of
    IdentityDownloaderFast / Slow which replaces it (issue 2C) no error is logged at all.
  - The restart in `testMutationsAfterOpen()` and in the open tests unloads the plugin and loads
    it again: the second start defragments the database (scheduled by the upgrade), then the
    database is checked once more with the unit test constructor.

## Differences to the golden files of `next`

`wot-format7-build0021.dump.txt` and `wot-format7-build0021.after-mutations.dump.txt` were
updated on the rewrite. Compared with `next`:

| What | `next` (format 7) | Rewrite after the upgrade |
| --- | --- | --- |
| `getConfig().getDatabaseFormatVersion()` | 7 | **8**: the test asserts `WebOfTrust.DATABASE_FORMAT_VERSION` |
| Trustee edition of each of the 13 Trusts (`Trust.getTrusteeEdition()`, new field) | does not exist | **-1** for all: new section `# TrusteeEditions` of the dump (empty on `next`, the test resolves the getter by reflection) |
| IdentityFetcher commands | 12 in the raw fixture, 0 after opening | **0**, deleted by `IdentityFetcher.deleteAllCommandsWithoutCommit()` in the upgrade. Same assertion. |
| M1 (`XoOIYo6b…`), the only ParsingFailed identity | `rawEdition=2 fetchState=ParsingFailed latestEditionHint=2`, request URI `…/WebOfTrust/2` | `markForRefetch()`: **`rawEdition=1 fetchState=NotFetched`**, request URI **`…/WebOfTrust/1`**, `latestEditionHint=2` unchanged |
| `Configuration.getConstantRandomPad()` (new field) | does not exist | **32 random bytes, not all zero**: asserted, not dumped |
| `Identity.getLastFetchedDate()` of `Fetched` OwnIdentitys never fetched from the network (O, E) and of B | `epoch` | the creation date (not dumped, asserted: no `Fetched` / `ParsingFailed` identity has `epoch`) |
| `Configuration.getLastDefragDate()` | unchanged | **epoch** after the upgrade (defragmentation scheduled), a current date after the restart |
| Everything else: identities, trusts (value, comment, truster edition), scores, puzzles, configuration entries | as in the golden file | **identical** |

After `mutate()` (`wot-format7-build0021.after-mutations.dump.txt`) the differences are:

- M1: `rawEdition=1 fetchState=NotFetched` as above (`mutate()` removes O's trust to it, which
  doesn't change its edition).
- M3 (`9c57T1yN…`): `latestEditionHint=0` instead of 9. The hint 9 from the new trust list of S
  is stored as `EditionHint` / `Trust.getTrusteeEdition()` (S -> M3 `trusteeEdition=9`), not in
  the legacy `Identity.getLatestEditionHint()` (edition hint import, T6).
- M2 (`rhiNEDWc…`): `fetchState=Fetched` instead of `NotFetched`. On `next` the Score changes of
  `mutate()` refetch it; on the rewrite an identity is only refetched if its best capacity
  changes from 0 to > 0, which is not the case here (refetch semantics, issue 3 / 11).
- The `# TrusteeEditions` section: the trusts imported from the new edition of S carry the
  editions of its trust list (M3: 9, C: 4), all others stay at -1, including the trusts set by
  `setTrust()` (G -> S) and the trusts re-created by `restoreOwnIdentity()` /
  `deleteOwnIdentity()`, which copy the old value.
- Without the date fix of the upgrade (`Identity.upgradeDatabaseFormatVersion7WithoutCommit()`),
  `deleteOwnIdentity(E)` would fail the integrity test: E is `Fetched` with a last fetch date of
  `epoch`, as build0021 stored it for every OwnIdentity, and the rewrite copies that date to the
  date of last change of the converted identity ("mLastChangedDate is before mCreationDate").
  The upgrade sets it to the creation date, as the rewrite's `OwnIdentity` constructor does.

Also see the "Expected" notes of the T5 / T6 lifecycle and hint golden files for the behaviour of
`restoreOwnIdentity()` and of the edition hint import on the rewrite.

## The upgrade: decisions

- **No bootstrap of EditionHints ("option A").** The old database only has the highest hint per
  identity (`Identity.getLatestEditionHint()`), not which truster gave it, so no `EditionHint`
  can be derived from it and nothing is re-downloaded. IdentityDownloaderFast subscribes to the
  OwnIdentitys and their direct trustees at every `start()`, everything else converges as the
  trusters re-insert (at most about 3 days per hop). Re-downloading all identities ("option B")
  would cause an O(n²) burst during the adoption, and needs synthetic hints.
- **No notification of the IdentityDownloaders.** `Db4oDatabaseUpgrade` runs before
  `IdentityDownloaderController.start()`. `IdentityDownloaderFast.start()` recreates its commands
  from the database, IdentityDownloaderSlow has no hints after the upgrade and its
  `getShouldFetchState()` falls back to `shouldFetchIdentity()`. The test asserts that the first
  Score computation after the upgrade (`verifyAndCorrectStoredScores()`) logs no "Correcting
  wrong IdentityFetcher shouldFetch state" error (or "Correcting wrong IdentityDownloader
  state" with the `selfTest()` of issue 2C) and corrects nothing.
- `markForRefetch()` is only called on non-own ParsingFailed identities:
  `OwnIdentity.markForRefetch()` only logs an error.
- The upgrade only works in one direction: an older WoT refuses a database of format 8. Hence
  the backup.
- `testTrusterEditionOfRestoredIdentity` pins the same behaviour as on `next`.
- `XMLTransformer.importIdentity()` returns `ImportIdentityStatistics` on the rewrite and `void`
  on `next`. The test ignores the return value.
