# Score TNR: expected differences on the IdentityFetcher rewrite branch

Branch compared: `origin/issue-0003816-IdentityFetcher-rewrite` (fa4626f3) against `next`
(830a28c5), file `src/plugins/WebOfTrust/WebOfTrust.java` and `Identity.java`.

Tests: `ScoreGoldenGraphTest` (T2.1), `ScoreOrderIndependenceTest` (T2.2),
`ScoreRemoveOwnDistrustTest`, `RandomEventsVsRebuildTest` (T2.3), `RefetchSemanticsTest` (T7.1),
`SeedIdentitiesTest` (T7.3), all in `test/plugins/WebOfTrust/tnr/`.

On the rewrite branch the golden files of `next` stay unchanged; where the output of the
rewrite differs it is pinned in a `*.rewrite.txt` file next to it, which the tests use instead
(see `tnr.GoldenFiles`). The differences were confirmed by running the tests on the rewrite, see
the section "Confirmed on the rewrite" at the end.

## Score values: no difference expected

The functions which compute Score values, ranks and capacities are identical on both branches:
`capacities[]` (public on the rewrite, protected on `next`), `computeCapacity`,
`computeScoreValue`, `computeRankFromScratch_Caching`, `updateRanksAfterDistrustWithoutCommit`,
`updateCapacitiesAfterDistrustWithoutCommit` (including the fix of issue #36 in
`updateRanksAfterDistrustWithoutCommit`, see below).

`computeAllScoresWithoutCommit`, `updateScoresWithoutCommit` and
`updateScoresAfterDistrustWithoutCommit` differ only in how they notify the fetcher: the rewrite
collects the start / abort fetch commands in two `IdentityHashSet`s and sends them after all
Scores were updated, and checks the downloaders with `IdentityDownloader.selfTest(Identity)`
instead of `getShouldFetchState(String)`. The Score values, ranks and capacities they store are the same.

So these golden files must match byte for byte on the rewrite:

- `golden-graph.txt`, `golden-graph-seed-distrusted.txt`, `golden-graph-seed-removed.txt`
  (`ScoreGoldenGraphTest`)

and `ScoreOrderIndependenceTest`, `RandomEventsVsRebuildTest` must pass unchanged.

## Incremental-computation self-checks are off on the rewrite

On `next`, with assertions enabled (as in the unit tests), every incremental Score update is
checked against a full recomputation by `assert(computeAllScoresWithoutCommit())` at the end of
`updateScoresWithoutCommit()` and in `finishTrustListImport()`. On the rewrite these asserts are
`assert(DEBUG_INCREMENTAL_SCORE_COMPUTATION ? computeAllScoresWithoutCommit() : true)` with
`DebugConfiguration.DEBUG_INCREMENTAL_SCORE_COMPUTATION = false`. An incremental bug then no
longer throws an `AssertionError` at the faulty step, wrong Scores are committed and only found
by `verifyAndCorrectStoredScores()`.

The Score TNR don't depend on these asserts: they compare dumps and call
`verifyAndCorrectStoredScores()` themselves.

## Fixed on both branches (issue #36)

`ScoreRemoveOwnDistrustTest` (issue #36): removing a trust <= 0 given by an OwnIdentity to an
identity which others trust positively gives that identity a rank, but its trustees got no Score
until the next full recomputation. `updateScoresWithoutCommit()` treats every removed trust as a
distrust and `updateRanksAfterDistrustWithoutCommit()` only created the Score of the "distrusted"
identity. On `next` with assertions enabled the removal threw an `AssertionError`; on the rewrite
it silently commits the wrong Scores (see above). It is fixed on `next` by creating the missing
Scores of the trustees in `updateRanksAfterDistrustWithoutCommit()`, which is identical on both
branches: the same change, merged from `next`, fixes the rewrite.

## Known defect of `next`, fixed on the rewrite

On `next` (`RefetchSemanticsTest`, row "H: 100, O: 0 -> removed"): a capacity change from 0 to
> 0 caused by a removed trust does not call `markForRefetch()` in the incremental computation,
only in the full one. Fixed on the rewrite, see "Confirmed on the rewrite".

## Refetch semantics: expected difference

`refetch-semantics.txt` (`RefetchSemanticsTest.testRefetchTable`) and
`RefetchSemanticsTest.testRefetchOfParsingFailedEdition`:

`Identity.markForRefetch()` on an edition whose FetchState is `ParsingFailed`:

- `next`: only decreases the edition, keeps `ParsingFailed`: `ParsingFailed@3` becomes
  `ParsingFailed@2`; the fetcher downloads `raw + 1` = 3, the unparseable edition, again.
- rewrite: decreases the edition and sets `NotFetched`: `NotFetched@2`,
  `getNextEditionToFetch()` = 2.

Every `ParsingFailed@3` row which `next` shows as
`fetchState=ParsingFailed rawEdition=2 nextEditionToFetch=3` is expected to become
`fetchState=NotFetched rawEdition=2 nextEditionToFetch=2`. All other rows should be identical.
The rewrite's behavior looks like the intended one.

## Seed identities: expected differences

Written before `next` was merged into the rewrite (the seed list is merged now, see
"Confirmed on the rewrite"):
`SeedIdentitiesTest` must fail on the rewrite as it is today, which is the purpose of T7.3: the
rewrite still has the seed list of 2020 (xor at 1531, Toad, Bombe at 19619, zidel, operhiem1)
instead of the one of `next` (xor at 1615, Bombe at 24098, HieronymusCH, Adilson_Lanpo, ArneBab).
Merging must keep the seed list of `next`. All seed golden files (`../seeds/*.txt`) contain the
seed URIs and thus differ as long as the lists differ.

Once the seed list is merged, one difference remains in `seeds/existing-seeds-after.txt`
(`testUpdateExistingSeeds`), from the rewrite's `createSeedIdentities()`, which only updates an
existing seed if `getNextEditionToFetch() < seed edition` and uses `forceSetEdition()`:

- a seed `Fetched` at the edition before the one of the list (xor `Fetched@1614`): `next` changes
  it to `NotFetched@1615`, the rewrite keeps `Fetched@1614`. Both fetch edition 1615 next.
- a seed `ParsingFailed` at a lower edition, or `NotFetched` at a lower edition: identical
  (`NotFetched@<seed edition>`).
- a seed at a higher edition, or `Fetched` at the seed edition: unchanged on both.

## API differences handled by tnr.Compat and tnr.TrustAccess

- `Compat.getRawEdition()`: `Identity.getEdition()` on `next`, `getRawEdition()` on the rewrite.
- `Compat.getNextEditionToFetch()`: the rewrite's `Identity.getNextEditionToFetch()`; on `next`
  emulated from what `IdentityFetcher` (613-616, 649-652) fetches: the raw edition if
  `NotFetched`, otherwise the raw edition + 1.
- `TrustAccess` calls by reflection functions which are not public, with the same parameters on
  both branches: `setTrust(Identity, Identity, byte, String)`,
  `setTrustWithoutCommit(Identity, Identity, byte, String)` (returns `void` on `next`, `Trust` on
  the rewrite), `removeTrustWithoutCommit(Trust)`, `beginTrustListImport()`,
  `finishTrustListImport()`, `abortTrustListImport(Exception)`, `getIdentityFetcher()` (returns
  `IdentityFetcher` on `next` and `IdentityDownloaderController` on the rewrite; only used as a
  lock), `getDatabaseFile()` (public on the rewrite), the field `mFullScoreComputationNeeded`,
  `createSeedIdentities()`, `Identity.storeAndCommit()`.
- The tests set fetch states with the public `Identity.forceSetEdition()` and
  `forceSetCurrentEditionFetchState()`, which exist on both branches; the rewrite's
  `forceSetEdition()` additionally rejects negative editions.

## Confirmed on the rewrite

Run of the tests on branch `rewrite-merge-next` at 2db8abca (the rewrite with `next` and the
fixes of batch 1 merged). `ScoreGoldenGraphTest`, `ScoreOrderIndependenceTest`,
`ScoreRemoveOwnDistrustTest` and `RandomEventsVsRebuildTest` pass unchanged, as expected.

### `refetch-semantics.rewrite.txt` (`RefetchSemanticsTest`)

1. **ParsingFailed@3 refetched** (expected above): every row in which `next` shows
   `fetchState=ParsingFailed rawEdition=2 nextEditionToFetch=3` shows
   `fetchState=NotFetched rawEdition=2 nextEditionToFetch=2`.
   `testRefetchOfParsingFailedEdition()` asserts the rewrite's value now.
2. **Refetch only if the best capacity changes from 0 to > 0** (batch 1, commit 11e3f69d
   "WebOfTrust: Refetch only if the best capacity changes from 0 to > 0", Mantis 6471):
   - rows "O: none -> 0" and "O: -50 -> 0" (capacity stays 0): no refetch any more.
     `next`: NotFetched@7 -> NotFetched@6, Fetched@5 -> NotFetched@5,
     ParsingFailed@3 -> ParsingFailed@2.
   - rows "O2: 100, O: 0 -> 100" (capacity 0 -> 40 in O's tree, but already 40 in O2's tree):
     no refetch any more. `next`: same refetches as above.
   - row "H: 100, O: 0 -> removed" (capacity 0 -> 16 by removing a trust): the incremental
     computation now refetches like the full one: NotFetched@7 -> NotFetched@6,
     Fetched@5 -> NotFetched@5, ParsingFailed@3 -> NotFetched@2. `next` (incremental):
     unchanged NotFetched@7, Fetched@5 and ParsingFailed@3. The test
     `testCapacityIncreaseByRemovedTrustDoesNotRefetch()` of `next` is called
     `testCapacityIncreaseByRemovedTrustRefetches()` on the rewrite and asserts
     `fetchState=NotFetched rawEdition=5 nextEditionToFetch=5` for the incremental computation
     (`next`: `fetchState=Fetched rawEdition=5 nextEditionToFetch=6`).

### `seeds/existing-seeds-after.rewrite.txt` (`SeedIdentitiesTest.testUpdateExistingSeeds`)

3. **Seed Fetched at the edition before the one of the list** (expected above): xor stays
   `Fetched@1614` (`next`: `NotFetched@1615`). All other seed files are identical: the seed
   list of `next` was merged into the rewrite. Batch 1 (commit 2607756e
   "WebOfTrust.createSeedIdentities(): Notify the IdentityDownloaders of raised seed editions")
   does not change the dump, it only notifies the downloaders.
