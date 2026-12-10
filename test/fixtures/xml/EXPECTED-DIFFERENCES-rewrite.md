# Identity XML TNR: expected differences on the IdentityFetcher rewrite branch

The golden files in this directory (`*.next.xml`, `*.next.txt`) pin the behaviour of branch
`next`. This file lists the differences expected when the same tests
(`plugins.WebOfTrust.tnr.Xml*Test`, `IntroductionXmlGoldenTest`) run on
`origin/issue-0003816-IdentityFetcher-rewrite`. They were derived by reading the code of the
rewrite (`git show origin/issue-0003816-IdentityFetcher-rewrite:<path>`), not by running the
tests there. Each difference must be reviewed: either it is intended (then commit a
`*.rewrite.*` golden file next to the `*.next.*` one) or it is a regression.

They were then confirmed by running the tests on the rewrite, see "Confirmed on the rewrite" at
the end; the `*.rewrite.*` golden files override the `*.next.*` ones there (`tnr.GoldenFiles`).

## Export (`XmlExportGoldenTest`, `export-own-identity.next.xml`)

The rewrite exports the trustee edition `Identity.getLastFetchedMaybeValidEdition()` instead of
the raw edition of the request URI (rewrite `XMLTransformer.java` 279-298, with a FIXME about
introducing a new XML format version for this):

| Trustee | State                        | `next` exports | rewrite exports |
|---------|------------------------------|----------------|-----------------|
| S       | never fetched (raw 0)        | `/0`           | `/-1`           |
| C       | Fetched at 5                 | `/5`           | `/5`            |
| M1      | raw edition 7, NotFetched    | `/7`           | `/6`            |
| M2      | ParsingFailed at 3           | `/3`           | `/2`            |
| A       | never fetched, edition hint 10 | `/0`         | `/-1`           |

The expected rewrite output is `import/o-exported-by-rewrite.xml` (same content as
`export-own-identity.next.xml` with these editions; root Version is 20 on both branches).
`export-own-identity-no-trustlist` and `export-own-identity-empty-trustlist` should be identical.
The 512 trustee cap and its selection (descending last-fetched date) are unchanged.

## Import (`XmlImportGoldenTest`, `import-results/*.next.txt`)

- **Edition rule**: the rewrite drops every file with `newEdition <= getLastFetchedEdition()`
  (rewrite `XMLTransformer.java` ~501). `next` re-imports the same edition if it is
  ParsingFailed. So `testSameEditionReimportedIfParsingFailed` is expected to fail on the
  rewrite: A stays ParsingFailed at edition 5. Same edition when Fetched, older editions and
  same edition when NotFetched (`testSameEditionImportedIfNotFetched`) behave the same.
- **Edition hints**: the rewrite no longer stores the hints of trust lists in
  `Identity.mLatestEditionHint` (`latestEditionHint=` in the dumps) but as `EditionHint`
  objects handed to the `IdentityDownloaderController`, only if the publisher's capacity is
  `>= EditionHint.MIN_CAPACITY` and the hint is `>= 0`. Expected in the dumps:
  - known trustees keep their hint (e.g. in `a-v1`: S stays 0 instead of 3, O stays 0
    instead of 2, M2 stays 0 instead of 1; in `a-v1-then-v2` S stays 0 instead of 6);
  - trustees created from a trust list still get `max(edition, 0)` from the Identity
    constructor (C 4, M1 0), unchanged;
  - the publisher's own hint follows its fetched edition (`onFetched()`), unchanged.
- **Trusts**: the rewrite's `setTrustWithoutCommit()` also stores the edition hint the truster
  gave for the trustee in the `Trust`. `CanonicalDump` does not print it today; if it is added
  to the dump, every trust line differs.
- **Failed imports which modified the identity first** (`testCHKTrusteeURI`,
  `testInvalidTrusteeKeysWithCapacity`, `testShortRoutingKeyTrusteeWithCapacity`,
  `testImportOwnIdentity`): on `next` the publisher is marked ParsingFailed and the attributes
  of the failed file are nevertheless stored (see the bug note in `XmlImportGoldenTest`). On the
  rewrite `onFetchedAndParsedSuccessfully(newEdition)` is called *before* the trust list import
  and the error handler only marks ParsingFailed if `newEdition > getLastFetchedEdition()`. If
  db4o's rollback does not revert the object in memory (as observed on `next`), the identity is
  then already Fetched at `newEdition` in memory, the handler logs "Received an edition which we
  already have AND parsing of it failed!" and commits: the publisher would be stored as
  **Fetched** at the new edition with the trust list of the old edition. To be checked: this
  would be a regression (the edition is never refetched and its trust list is never imported).
- **Unknown publisher** (`testUnknownIdentityIgnored`): the rewrite throws a RuntimeException
  internally which ends in the "double fault" handler; the database is unchanged, as on `next`.
- **Score / capacity of the publisher**: the rewrite throws if the publisher has no Score
  although `shouldFetchIdentity()` is true; not reachable by these tests.
- The receiving OwnIdentity is `Fetched` at raw edition 0 right after `createOwnIdentity()` on
  `next` (`receiver-initial`); the OwnIdentity constructor differs on the rewrite (it is restored
  with `restoreEdition()`), check its line in every dump.

## Cross-version compatibility (`XmlCrossVersionCompatTest`)

These tests pin what the old nodes (`next`, build0021) do with files exported by the rewrite,
they are the network compatibility guarantee and must keep passing on `next`. On the rewrite
itself, trustee editions `-1` are ignored as hints (`editionHint >= 0` check) and the
`latestEditionHint` values differ as described above (M1 keeps 5 since it is created from the
URI; S keeps 5).

## Introduction (`IntroductionXmlGoldenTest`)

- Export of introductions and puzzles: no difference expected.
- `importIntroduction()`: the rewrite additionally stores an `EditionHint` for the introduced
  identity with the puzzle owner as source, and stores `getLastFetchedMaybeValidEdition()`
  (`-1` for a new identity) as the trustee edition of the trust 0 given by the puzzle owner.
  The dump `import-introduction-unknown-identity` should be identical as long as `CanonicalDump`
  does not print the trustee edition of trusts.
- `importIntroductionPuzzle()`: no difference expected. The time zone bug of
  `IntroductionPuzzle.mDateFormat` (instance initializer instead of static initializer) exists on
  both branches.

## Confirmed on the rewrite

Run of the tests on branch `rewrite-merge-next` at 2db8abca (the rewrite with `next` and the
fixes of batch 1 merged). `XmlCrossVersionCompatTest`, `IntroductionXmlGoldenTest` and the
export tests without trust list pass unchanged, as expected.

### Export (`export-own-identity.rewrite.xml`)

1. Trustee editions as in the table above: A `/-1`, S `/-1`, M2 `/2`, M1 `/6` (`next`: `/0`,
   `/0`, `/3`, `/7`); C `/5` on both. Everything else identical. The output equals
   `import/o-exported-by-rewrite.xml` (`XmlExportGoldenTest` checks it), so
   `XmlCrossVersionCompatTest` imports the real export of the rewrite into `next`. Batch 1
   (commit 5a7c992d "XMLTransformer: Keep exporting -1 for trustees which were never fetched")
   kept `-1`.
