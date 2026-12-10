# Edition hint import (T6): expected differences on the IdentityFetcher rewrite branch

Golden files in this directory are produced by
`test/plugins/WebOfTrust/tnr/EditionHintImportTest.java` on branch `next`. The rewrite's rules
come from reading its `XMLTransformer.importIdentity()` (~620-800), `importIntroduction()`
(~972-1100) and `network/input/EditionHint.java`, not from running the test there.

## Rules of `next` (pinned in `trust-list-import.txt`)

| T: (bestScore, bestCapacity) | import done | hint for known K accepted | unknown U created | hint of new U |
|---|---|---|---|---|
| (>0, >0) | yes | only if higher than K's hint | yes | max(hint, 0) |
| (0, >0) | yes | no | yes | max(hint, 0) |
| (<0, >0) | yes | no | yes | max(hint, 0) |
| (0, 0), e.g. puzzle solver | yes, trust to K stored | no | no | - |
| (<0, 0) | no (`shouldFetchIdentity()` false) | no | no | - |
| not in trust tree | no | no | no | - |
| OwnIdentity | yes | only if higher | yes | max(hint, 0) |
| (>0, 0) | unreachable with correct Scores, see `testPositiveScoreImpliesCapacity()` | | | |

- Hints only increase (`Identity.setNewEditionHint()`), a hint of -1 never increases a hint and
  creates U with hint 0.
- An accepted hint stores an `UpdateEditionHintCommand` for K.
- `hints-only-increase.txt`: hints of an older edition of the trust list are ignored; a remote
  identity can raise the hint of an OwnIdentity (and an `UpdateEditionHintCommand` is stored for
  it).
- `introduction-puzzle-solution.txt` (Mantis 6930): an unknown solver is created with the edition
  of its solution as hint, a known solver's edition is ignored even if higher.

Suspected bugs on `next` (Mantis 6470): the bestScore > 0 rule only protects known trustees, the
hint of a T with bestScore <= 0 is still used for the trustees it creates; hints about
OwnIdentitys are accepted.

## Expected differences on the rewrite

1. Hints are accepted if `bestCapacity >= EditionHint.MIN_CAPACITY`, regardless of the score
   (`MIN_CAPACITY` is 0 with the legacy reference implementation, 1 otherwise). For
   (0, >0) and (<0, >0) hints for K become accepted.
2. A hint of -1 is ignored (no `EditionHint` stored).
3. Hints are stored as per-(source, target) `EditionHint` objects and fed to the
   `IdentityDownloaderController`; `Identity.getLatestEditionHint()` is no longer updated by the
   import. Expect `latestEditionHint=5` for K in every case, and no `UpdateEditionHintCommand`.
   New trustees still get `max(hint, 0)` from the `Identity` constructor.
4. Trust list editions `<= getLastFetchedEdition()` are dropped (same result as `next` for the
   older edition 2 in `hints-only-increase.txt`).
5. Puzzle solutions: the hint is stored as an `EditionHint` attributed to the puzzle owner (not
   the solver), so a known solver's published edition is used as hint as well;
   `latestEditionHint` stays as on `next`. The Trust of 0 is set with the solver's last fetched
   edition as trustee edition.
6. The `fetcherCommands=` part of each line will differ (see 3).

## Confirmed on the rewrite

Run of `EditionHintImportTest` on branch `rewrite-merge-next` at 2db8abca (the rewrite with
`next` and the fixes of batch 1 merged). The rewrite's output is pinned in the `*.rewrite.txt`
files, which override the golden files of `next` there (`tnr.GoldenFiles`).
`testPositiveScoreImpliesCapacity()` passes unchanged.

1. **`fetcherCommands=[]` on every line** (item 6 above): the legacy `IdentityFetcher` is not
   used, no `StartFetchCommand` / `UpdateEditionHintCommand` is stored. `next`:
   `[StartFetchCommand]` for every K and U, plus `UpdateEditionHintCommand` where a hint was
   accepted.
2. **`latestEditionHint` of known identities not changed by the import** (item 3):
   - `trust-list-import.rewrite.txt`: K stays 5 for the higher hint 8 of a truster with
     bestScore > 0 (`next`: 8) and of an OwnIdentity (`next`: 8). U is created with
     `max(hint, 0)` as on `next`, so all other lines are identical apart from 1.
   - `hints-only-increase.rewrite.txt`: K stays 5 (`next`: 9, then 12), the OwnIdentity O stays
     0 (`next`: 4, and an `UpdateEditionHintCommand`). The older edition 2 is ignored on both.
     Hints about OwnIdentitys which aren't being restored are also ignored by
     `IdentityDownloaderSlow` (batch 1, commit 12803c94), which the dump does not show.
3. **Puzzle solutions** (`introduction-puzzle-solution.rewrite.txt`): only the fetcher commands
   differ (1). The solution with the edition -1 is accepted as on `next` (U created with hint
   0) thanks to batch 1, commit af2d945c "XMLTransformer: Accept puzzle solutions with the
   edition -1".

Not visible in these golden files, thus not confirmed by them: items 1, 2 and 5 above (which
hints become `EditionHint` objects, attributed to which source).
