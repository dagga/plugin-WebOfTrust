# DatabaseUpgradeFromFormat7Test on the IdentityFetcher rewrite branch

Branch `issue-0003816-IdentityFetcher-rewrite` (examined at commit `fa4626f3`, 2025-09-06)
changes the database format from 7 to 8. Users have format 7 databases created by build0021,
so the upgrade 7 → 8 is the main risk of merging the rewrite. This test is the check for it.

On `next` the test opens the fixtures with `new WebOfTrust(path)`. Both `next` and the fixtures
use format 7, so this only checks that the current code can open release databases without
changing them. On the rewrite the test cannot run unchanged, as explained below.

## Why the test cannot run unchanged on the rewrite

- `WebOfTrust.DATABASE_FORMAT_VERSION` is 8 (`WebOfTrust.java:120`).
- The unit test constructor `WebOfTrust(String databaseFilename)` (`WebOfTrust.java:386-393`)
  does not upgrade. It throws `RuntimeException("Database format version mismatch. Found: 7;
  expected: 8")` for every fixture.
- The upgrade code `upgradeDB()` (`WebOfTrust.java:726`) is private. Only `runPlugin()`
  (`WebOfTrust.java:297`) calls it, so it only runs when the plugin is loaded into a node.
  `upgradeDB()` needs `mConfig`, `mPuzzleStore`, `mFetcher` and `mSubscriptionManager` to
  exist. In the unit constructor they are created after the format check.

## Proposed ways to run it

### A. Single-node test (no production change)

`DatabaseUpgradeFromFormat7NodeTest extends AbstractSingleNodeTest`, with
`shouldTerminateAllWoTThreads() == true`. It needs a small hook in the test base class
`AbstractMultiNodeTest` (test code only):

```java
/** Called for each node after it is created and before WoT is loaded into it. */
protected void beforeLoadingWoT(Node node) throws IOException { }
```

`setUpNodes()` calls the hook just before `loadWoT(mNodes[i])`. The test overrides it to copy the
fixture to `new File(node.getUserDir(), "WebOfTrust/WebOfTrust.db4o")`. That is the path
`WebOfTrust.getDatabaseFile()` uses: `getUserDataDirectory()` is `node.getUserDir()/WebOfTrust`
and `DATABASE_FILENAME` is `"WebOfTrust.db4o"`. The test creates the directory itself. After
that the test makes the same assertions on `getWebOfTrust()`.

`runPlugin()` does more than the unit constructor, so the node test must allow for it:
- It defragments the database. This has no visible effect.
- It deletes the fetcher commands. The rewrite's `IdentityDownloaderController` starts with the
  node and may store its own objects.
- `createSeedIdentities()` adds the seed identities of the branch. Remove the IDs of
  `WebOfTrustInterface.SEED_IDENTITIES` from the dump before comparing. The seed lists of `next`
  and the rewrite differ.
- `IntroductionServer` may create new `OwnIntroductionPuzzle`s for O, which publishes puzzles.
  Compare only the 4 puzzles of the fixture.
- `IdentityInserter` may insert O, A, E and F into the local store. That changes their editions
  and `lastInsertDate`. If it happens before `terminateSubsystemThreads()`, the identity lines
  of the own identities change.

This path tests exactly what users will run. It is slower, and it may need masking because of
the timing effects listed above.

### B. Package-private upgrade entry point (production change, needs approval)

For example, in the unit test constructor of the rewrite: create `mPuzzleStore`,
`mSubscriptionManager` and `mFetcher` first, then call `upgradeDB()` instead of throwing. This
is the order `runPlugin()` uses. `upgradeDB()` already throws for formats it cannot upgrade.
Another option is a separate package-private constructor `WebOfTrust(String, boolean upgrade)`.
With this change the unit test runs as it is, and it is fast and deterministic. **This changes
`src/` and must be approved first.**

Recommendation: use B for the exact dump comparison and A as a smoke test of the real startup
path.

## Expected result today

`upgradeDatabaseFormatVersion7()` (`WebOfTrust.java:1028-1081`) deletes the commands of the
legacy IdentityFetcher. It then initializes the configuration's random pad, calls
`markForRefetch()` on ParsingFailed identities, sets the trustee edition of every Trust to -1,
and finally **throws `UnsupportedOperationException("The code of this branch is not finished
yet, please do not use it: ...")`**.

- With A: `upgradeDB()` rolls back and rethrows. The `catch` in `runPlugin()` calls
  `terminate()`, then runs `assert(false) : e`. With `-ea`, which the tests use, this throws an
  `AssertionError` whose message is the `UnsupportedOperationException`. The plugin does not
  load. The rollback leaves the database at format 7.
- With B: the constructor throws the same `UnsupportedOperationException`.

**The test fails until `upgradeDatabaseFormatVersion7()` is finished. This blocks the merge.**

## Expected differences once the upgrade is implemented

Compared with the golden files of `next` for the fixtures (`wot-format7-build0021.dump.txt`):

| What | `next` (format 7) | Rewrite after the upgrade |
| --- | --- | --- |
| `getConfig().getDatabaseFormatVersion()` | 7 | **8** (change `FIXTURE_FORMAT_VERSION` or make it a `Compat` value) |
| Trustee edition of each of the 13 Trusts (`Trust.getTrusteeEdition()`, new field) | does not exist | **-1** for all. Add it to the dump through a `Compat` function which returns nothing on `next`. |
| IdentityFetcher commands | 12 in the raw fixture (10 `StartFetchCommand`, 2 `UpdateEditionHintCommand`, see `wot-format7-build0021.stored-classes.txt`), 0 after opening: the unit constructor's `IdentityFetcher.start()` deletes them | **0**, deleted by `IdentityFetcher.deleteAllCommandsWithoutCommit()` in the upgrade. The assertion `countFetcherCommands() == 0` stays the same. |
| M1 (`XoOIYo6b…`), the only ParsingFailed identity | `rawEdition=2 fetchState=ParsingFailed latestEditionHint=2`, request URI `…/WebOfTrust/2` | `markForRefetch()` → `decreaseEdition()`: **`rawEdition=1 fetchState=NotFetched`**, request URI **`…/WebOfTrust/1`**. `decreaseEdition()` does not change the edition hint, so it stays 2 if the rewrite still reports the old hint. |
| `Configuration.getConstantRandomPad()` (new field) | does not exist | **32 random bytes, not all zero**. Random, so assert only the length and that it is not zero. |
| Everything else: identities, trusts (value, comment, truster edition), scores, puzzles, configuration entries | as in the golden file | **identical** |

Planned changes that are not implemented yet:
- The FIXME in `upgradeDatabaseFormatVersion7()` plans to re-download all identities to create
  the new `EditionHint` objects, probably with `markForRefetch()` on every identity. If that
  is done, every Fetched identity becomes NotFetched (S, M2, B, E, O). Every identity that is
  already NotFetched or ParsingFailed loses one edition (C, H, M3 stay at 0; A 4 → 3; F 3 → 2).
  Update the golden file only once this has been decided and reviewed.
- New persistent classes (`EditionHint`, `IdentityDownloaderFast.DownloadSchedulerCommand`,
  `StartDownloadCommand`, `StopDownloadCommand`) may exist after the IdentityDownloader starts.
  They are not part of the dump.
- The upgrade only works in one direction: an older WoT refuses a database of format 8.
- `testMutationsAfterOpen` and `testTrusterEditionOfRestoredIdentity` also cover behaviour that
  the rewrite changes on purpose: edition hint import (T6) and the OwnIdentity lifecycle (T5).
  Their golden file may therefore differ for those documented reasons, not because of the
  upgrade.
- `XMLTransformer.importIdentity()` returns `ImportIdentityStatistics` on the rewrite and `void`
  on `next`. The test ignores the return value, so it compiles on both branches.
