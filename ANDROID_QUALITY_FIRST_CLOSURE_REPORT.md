# Android Quality-First Closure Report

**Report date:** 2026-12-05 (all timestamps UTC; final update after the exact-SHA CI acceptance)
**Repository:** `laith20218/cms-platform-manus` — **final integration branch `test/android-quality-first-closure` @ `c60fc1057826cc0b636f599a686a9ebafa771978`**, open PR [#230](https://github.com/laith20218/cms-platform-manus/pull/230) (NOT merged)
**Author:** the quality-first closure agent. Every claim cites the SHA and run it was produced on. Pushing this time was performed over the owner-provided secure channel (a fine-grained PAT stored in a mode-600 credential file outside the repo; the token never appears in any branch, commit, file, log, or report).

---

## 0. Executive summary — GO/NO-GO

**Decision: NO-GO for merge (owner product decisions remain open). NO-GO for release. GO for everything the environment could prove — and this time it is proven on the exact final SHA.**

The prior report's primary blocker — "pushing is blocked, the exact candidate SHA has zero CI runs" — is **removed**: the 12 work branches were pushed (normal, non-force), every remote SHA was verified byte-identical, and **all three required workflows are GREEN on the exact final integration SHA `c60fc10`**:

| Workflow | Run on `c60fc10` | Result |
|---|---|---|
| Android Quality Gate (JVM + lint + APKs) | [#30 / 47532466465](https://github.com/laith20218/cms-platform-manus/actions/runs/47532466465) | **success** |
| Android Offline Runtime (API 29 + 35 connected matrix) | [#338 / 47532466474](https://github.com/laith20218/cms-platform-manus/actions/runs/47532466474) | **success** (both legs, 12/12 steps) |
| CI/CD Pipeline (full: security gate, scans, backend, frontend, Postgres integration, Lighthouse) | [#684 / 47532461313](https://github.com/laith20218/cms-platform-manus/actions/runs/47532461313) | **success** (all 6 runnable jobs; deploy jobs skipped by design) |
| CI/CD Pipeline (PR event, same SHA) | [#685 / 47532466475](https://github.com/laith20218/cms-platform-manus/actions/runs/47532466475) | **success** |

The first push of the tree (`cdc0985`) produced the same green Android gates but **failed the pipeline's Backend Tests job** — run [47530669765](https://github.com/laith20218/cms-platform-manus/actions/runs/47530669765). Root cause (§6.1): the NEW F4 concurrency test's own fixture had two defects (a cache double that broke the issuance→sync cache contract, and an asymmetric race assumption). The test had never actually run to green anywhere — locally it skips (no Docker), and CI's Testcontainers ran it for real. Fixed in `c60fc10` (test-only, +100/−15), re-pushed, and the full pipeline is green including that exact test. **This is precisely why same-SHA evidence matters, and why the merge bar "every required check green on the exact candidate SHA" is now met with evidence rather than claims.**

What still blocks MERGE (cannot be decided by an agent):
1. **Owner product decisions (§6.2):** (a) offline Ordering grading semantics (currently order-insensitive set equality); (b) fate of local unsubmitted answers when content is revoked (currently: honest deletion, unrecoverable); (c) written confirmation of the omitted-image policy (packages issue with counted omissions + visible banners, never labeled complete).
2. **Physical-device audio/video evidence** does not exist (CI is emulator-only) — a release blocker to record on a real device, not something this environment can produce.

What still blocks RELEASE: the above, plus the owner-only steps in §10 (production endpoint/public verification key, signed APK, privacy/legal review, final release approval).

---

## 1. Phase 0 — re-established truth (live)

**Baseline (verified again this session):** `origin/main` = `3891a9651726cc50b1042cc7121d1b636981dfa7` (Merge PR #228, unchanged since the snapshot). The prior session's SHA discrepancy is resolved and stands: `cf1288d` = `d902d1f` + a one-line CI trigger change; code trees identical.

**Where the "lost" local work was found:** the previous session (2026-12-05, 10:48–13:42 UTC) had preserved everything under `/home/z/my-project/cms-platform-manus` — the final branch `test/android-quality-first-closure` at `cdc0985`, its 11 component branches, and a draft of this report. Nothing needed re-implementation; this session verified the tree, re-ran the suites, pushed, and closed the CI-evidence gap.

**Push record (this session, ~14:38 UTC):** 12 branches pushed with a normal (non-force) push — `test/android-quality-first-closure`, `docs/android-quality-first-closure`, and the 10 fix/CI branches. Every remote SHA verified equal to the local SHA (`git ls-remote` vs `git rev-parse`, all 12 OK). `main` was never touched; no branch was deleted or force-moved; nothing was deployed, signed, or published.

**Open PRs now:** [#230](https://github.com/laith20218/cms-platform-manus/pull/230) `test/android-quality-first-closure` → `main` (OPEN, **not merged** — the merge conditions in §0 are not all met) and #229 (the OLD distinct offline-experience PR, untouched).

**Secret hygiene (verified, not assumed):** tree-wide scan for token patterns (`github_pat_`, `gh[pousr]_`, AWS keys, private keys), a fragment-scan of the full `main..c60fc10` diff and recent commit payloads for the actual PAT used, password/api-key/Bearer patterns in the diff — **zero matches**; working tree clean; the CI Security Artifact Gate and secret-scan jobs are green on the final SHA.

---

## 2. Branch graph and SHAs (final)

```
main 3891a965 ── cf1288d ── 5929997 ── 553a736 ── 669a44a ── 59c0910 ── 4774cb3 ── 29771e4 ── 491741d ── 218d1ef ── a11182e ── 55e799b ── ec7a12a ── f9bded7 ── cdc0985 ── c60fc10  ← FINAL HEAD
                 (prior     (F3-1    (F3-2/3/5  (F4-H1    (F5-C1    (F7-H1/   (F12-M1/  (F10-1/  (CI trig-  (F11-F1   (integration (review     (merge       (F12 device   (F4 fixture
                  integra-   web set  option    unique    quota     M2/M3)    M2+F4-L3  F5-H5    ger +     vector     commit)      hardening)  hardening)   tests)        CI-hardening)
                  tion)      types    images    index)    ledger)                        aside+   least-                                            [cdc0985]    [c60fc10]
                                                                                              sweep    privilege)
```

All 12 branches are on GitHub with remote SHAs byte-identical to local:

| Branch (pushed this session) | Head | Content |
|---|---|---|
| `fix/web-offline-set-types` | `5929997` | F3-1 Critical fix + web regression test |
| `fix/offline-content-completeness` | `553a736` | F3-2/3/5 High fixes + API tests + banners |
| `fix/offline-attempt-idempotency` | `669a44a` | F4-H1 High fix + migration + the 2 Postgres-gated concurrency tests |
| `fix/android-quota-reservation` | `59c0910` | F5-C1 Critical + H1–H4 fixes + ledger + 21 new tests |
| `fix/android-session-wipe-races` | `4774cb3` | F7-H1/M2/M3 fixes + ghost-row test |
| `fix/android-trusted-clock-gates` | `29771e4` | F12-M1/M2 + F4-L3 fixes + 2 tests |
| `fix/android-storage-durability` | `491741d` | F10-1/F5-H5 aside-rename + orphan sweeper + 6 tests |
| `ci/android-workflow-coverage` | `218d1ef` | Android workflow branch families + least-privilege/timeout hardening |
| `fix/contract-vector-refresh` | `a11182e` | F11-F1 vector regeneration + negative vector test |
| `fix/review-hardening` | `ec7a12a` | all independent-review Critical/High/Medium dispositions |
| `test/android-quality-first-closure` | **`c60fc10`** | **the integration branch — THE merge candidate (PR #230)** |
| `docs/android-quality-first-closure` | (this report's carrier) | the closure report committed to the repo |

---

## 3. Exact-SHA acceptance — the evidence the task demanded

**On the final integration SHA `c60fc1057826cc0b636f599a686a9ebafa771978`:**

| Workflow | Event | Run | Result |
|---|---|---|---|
| Android Quality Gate | push | [#30 / 47532466465](https://github.com/laith20218/cms-platform-manus/actions/runs/47532466465) | **success** — JVM 387/387, lint, both APKs |
| Android Offline Runtime | push | [#338 / 47532466474](https://github.com/laith20218/cms-platform-manus/actions/runs/47532466474) | **success** — API 29 leg 12/12 steps, API 35 leg 12/12 steps (connected suite incl. playback probes, store round-trips, OAEP, and the F12 anchor-persistence tests) |
| CI/CD Pipeline | push | [#684 / 47532461313](https://github.com/laith20218/cms-platform-manus/actions/runs/47532461313) | **success** — Security Artifact Gate 6/6, Security Scan 13/13, Backend Tests 10/10, Backend Integration (Postgres) 13/13, Frontend Tests 35/35, Lighthouse 12/12; docker/deploy jobs skipped by design (`if:` conditions) |
| CI/CD Pipeline | pull_request | [#685 / 47532466475](https://github.com/laith20218/cms-platform-manus/actions/runs/47532466475) | **success** — same jobs, same SHA |

**The intermediate SHA `cdc0985` (first push, superseded by the fixture fix):**

| Workflow | Event | Run | Result |
|---|---|---|---|
| Android Quality Gate | push | [#28 / 47530669907](https://github.com/laith20218/cms-platform-manus/actions/runs/47530669907) | **success** |
| Android Quality Gate | pull_request | [#29 / 47530793994](https://github.com/laith20218/cms-platform-manus/actions/runs/47530793994) | **success** |
| Android Offline Runtime | push | [#336 / 47530669772](https://github.com/laith20218/cms-platform-manus/actions/runs/47530669772) | **success** (both legs) |
| Android Offline Runtime | pull_request | [#337 / 47530794027](https://github.com/laith20218/cms-platform-manus/actions/runs/47530794027) | **success** (both legs) |
| CI/CD Pipeline | push | [#673 / 47530669765](https://github.com/laith20218/cms-platform-manus/actions/runs/47530669765) | **failure — Backend Tests job only** (the F4 test-fixture defect, §6.1) |
| CI/CD Pipeline | pull_request | [#683 / 47530793981](https://github.com/laith20218/cms-platform-manus/actions/runs/47530793981) | **failure — same single job, same root cause** |

No failure was hidden, retried-away, or re-run on the old SHA: the fix moved the head to `c60fc10` and the full matrix re-ran on the new SHA. Both failed runs remain visible in the repo's Actions history.

**Local verification re-run this session on the same final tree:**

| Suite | Result |
|---|---|
| Android JVM (`:app:testDebugUnitTest`, JDK 21 / SDK 35) | **387/387, 0 skipped** (task UP-TO-DATE against the morning run on identical inputs; XML re-counted this session: 33 suites, 387 tests, 0 failures) |
| Android lint (`:app:lintDebug`) | **BUILD SUCCESSFUL** (fresh run this session) |
| API (`dotnet test CMS.Tests`, .NET 9.0.321) after the fixture fix | **1254 passed / 0 failed / 40 skipped** — the 40 are the Postgres-gated tests (Testcontainers) that skip without Docker locally and run in CI; **both new F4 concurrency tests are in that 40 locally and ran green in CI #684/#685** |
| Offline sync semantics suite (targeted, after the fix) | **19/19** |
| Secret scan (tree + full diff + commit payloads) | **clean** |
| `git diff --check`, working tree | **clean** |

---

## 4. Finding matrix F1–F13 (state on the final tree `c60fc10`)

| # | Finding | Status | Evidence (fix SHA + tests + CI) | Residual risk |
|---|---|---|---|---|
| F1 | Playback instrumentation | **Closed (emulator, both APIs, final SHA)** | offline probes green in run #338 (prepare/play/seek/pause through the encrypted chunk store) | physical-device audio/surface evidence remains a release blocker (owner-side) |
| F2 | Honest sync outcomes | Closed | unchanged; F12 integration tests re-verified in #338 | none known |
| F3 | Complete content/types | **Mostly closed** | `5929997` (web set types), `553a736` + `ec7a12a` (option images counted/budgeted; package-level incompleteness banner on Android+web; 4 API tests + web tests) — re-verified green in #684/#685 | **Ordering semantics decision (owner)**: offline grading is order-insensitive set-equality (OfflineHandlers.cs:780–804); online exams exclude Ordering entirely; there is no online ordering semantics to match. Options: accept set semantics (current) or add an OrderingJson payload + ordered capture + sequence grading (a product change). Recorded as an open owner decision, Medium. |
| F4 | Answer/attempt semantics | **Closed — including under concurrency** | `669a44a`: partial UNIQUE index + migration `20261205121717`; DbUpdateException → honest `OFFLINE_SYNC_CONCURRENT_DUPLICATE`; **the two Postgres-gated concurrency tests ran GREEN in CI for the first time on #684/#685** (after fixture fix `c60fc10`) | migration has no duplicate-key pre-clean (INFO — the attempt_key column ships in the same never-deployed release train); revocation deletes pending answers locally by policy (documented owner decision, §6.2) |
| F5 | 10 GiB quota / concurrency | **Closed at write time** | `59c0910` + `ec7a12a` + `491741d`: `SharedQuotaLedger` — one lock; `grow` projects `used + EVERY store's reservations + delta` against exactly **10,737,418,240 bytes** (CachePolicy.kt:26, re-verified in code this session) and the 64 MiB disk floor; quota-checked sinks; package pre-gates + post-persist exact check; aside-then-rename publish + startup orphan sweeper; JVM suite green in #30/#338 | trim decrements use plaintext proxy bytes vs ciphertext reality (conservative over-eviction, documented); package `invalidate` failures swallowed (LOW — retry suggested) |
| F6 | Catalog threading | Closed | re-verified in audit | pre-existing one-time main-thread index load on first catalog open (Medium, pre-existing, bounded) |
| F7 | Session cleanup / isolation | **Closed** | `4774cb3` + `ec7a12a`: generation guards, `nativeSessionLock`, restore-401 full wipe, `commitEntryUnderWipeGuard`, wipe deletes `.bin/.tmp/.aside`; ghost-row unit test fails-on-bug — green in #30 | bridge generation guards remain check-then-act (envelope covered by the F7 compensation path — documented residual, LOW) |
| F8 | Exam-only download scope | Closed, server-validated | re-verified: exam→subject derivation, published+non-deleted, subject match, ExamQuestion join, entitlement | no HTTP-level exam-only integration test (test debt, Medium; handler-level and integration coverage stands) |
| F9 | Dead code | Closed | unchanged | — |
| F10 | Encrypted storage engine | **Closed** | `491741d` + `ec7a12a`: aside-then-rename in `commit()` (sole-copy pre-delete guarded, restore-on-failure, parent-dir fsync — re-verified in code this session), startup orphan sweeper (60 s live-transfer grace), sweeper tests 6/6; round-trip/abort-preserves instrumentation green on both APIs in #338 | envelope `wrapVersion` field for future crypto migration (Medium, documented) |
| F11 | RSA-OAEP + CI | **Closed** | `a11182e`: phase45 vector regenerated by the server's own generator on the current contract (SHA-256 + MGF1-SHA-1) + negative vector (MGF1-SHA-256 must fail); `218d1ef`: workflow families + `contents: read` + per-job timeouts — the vector tests ran green in #30, the security gates in #684/#685 | action SHA pinning is inconsistent across workflows (android SHA-pinned; ci/launch/migrate tag-pinned; the gate rejects @main/@master/@latest — Medium, documented policy) |
| F12 | Trusted clock | **Closed — with device-matrix evidence** | `29771e4` + `ec7a12a` (uncertain → deny; far-future → `Instant.MAX` fail-closed — re-verified in code: CmsApplication.kt:634); **`cdc0985`'s anchor-persistence instrumentation tests (restart re-derivation, real elapsedRealtime, rewind-beyond-tolerance fails closed, corrupted record never fabricates) ran GREEN on the API 29+35 matrix in runs #336, #337 and #338** | server sends no explicit `Date` header (anchor falls back to arrival wall reading within tolerance — LOW, documented) |
| F13 | WebView bridge | Closed | re-verified: method allowlists pinned by reflection tests, https+host+port URL policy, no file access, fail-closed | main-frame-only origin granularity (an iframe inside an allowlisted page reaches the bridge — Medium, pre-existing, documented) |

---

## 5. Content/asset coverage matrix

Question types enumerated from the domain (`CMS.Domain/Enums/Enums.cs`): exactly the 9 expected. (Unchanged from the prior report; all rows re-verified against the tree this session; the web offline player fix is covered by the green student-web suite in #684/#685.)

| Type | Serialized (server) | Android fallback | Web offline player | Grading (server) | Status |
|---|---|---|---|---|---|
| Mcq | ✓ | radio | radio | single-id equality | ✓ complete |
| TrueFalse | ✓ | radio | radio | same | ✓ complete |
| MultipleSelect | ✓ | checkbox set | checkbox set | exact set equality | ✓ complete |
| Ordering | ✓ | checkbox set | **checkbox set (fixed)** | set equality (order-insensitive — owner decision §6.2) | ✓ answerable (semantics decision open) |
| Clinical | ✓ | checkbox set | **checkbox set (fixed)** | set equality | ✓ answerable |
| ImageBased | ✓ + inline images | checkboxes + images | images + **checkbox set (fixed)** | set equality | ✓ answerable |
| Interactive | ✓ | checkboxes | **checkbox set (fixed)** | set equality | ✓ answerable |
| Essay | ✓ optionless | multiline | textarea | recorded, never auto-graded | ✓ complete |
| Matching | ✓ prompts/targets (pairs stripped) | per-prompt dropdowns | full board (multi-map) | MatchingPayload.Grade | ✓ complete |

**Omission policy (owner rule "never silently omit required content and still label the package complete"):** every unfetchable/over-cap/blank image — question OR option — is counted per question (OfflineHandlers.cs:218–309, incl. whitespace-only refs) and summed into a package-level incompleteness banner (Arabic + English, Android and web; verified in code this session on all three surfaces). Images ride the same budgets (1 MiB/image, 2 MiB/question, 8 MiB/package). The package still issues (a missing image never fails a valid package) but is **never presented as complete**.

**Cross-stack contract:** server serializer (System.Text.Json camelCase) ↔ Android Gson ↔ web parser — consistent; v3+ package guard fails closed with `unsupported_version`. Contract VECTOR evidence: phase36 + phase45 (regenerated) vectors produced by the server's own generator and consumed by Android JVM tests (green in #30). Residual: no cross-stack vector of a full question-payload plaintext (Medium, documented).

---

## 6. What CI caught this session (and how it was closed)

### 6.1 The F4 concurrency-test fixture defect (run 47530669765 → fix `c60fc10`)

The pipeline's Backend Tests job on the first push (`cdc0985`) failed exactly ONE test: `OfflineSyncConcurrencyPostgresIntegrationTests.ParallelDuplicateSync_NeverGradesTwice_ExactlyOneAttemptLog` — one of the two NEW Postgres-gated tests. Root cause was in the test's own fixture, not in the F4 production code:

1. **The cache double broke the production contract.** The sync handler reads `offline:{packageId}` from the cache BEFORE grading (OfflineHandlers.cs:452–455); issuance writes it (OfflineHandlers.cs:157–158). The fixture's Moq stub answered every `GetAsync` with null, so both racing syncs rejected the package as `PACKAGE_EXPIRED` and the race never started. The test had never run green anywhere: locally it SKIPS (no Docker → `PostgresFact` skips), and the prior session's "1254/0/40" never exercised it.
2. **An asymmetric race assumption.** The first `ContinueWith` read `task.Result` unconditionally, but the race is symmetric — EITHER handler may be the loser.

**Why this is a success story, not an embarrassment:** this is exactly the class of bug only real CI on the exact SHA can catch — the prior tree's evidence was split across SHAs precisely so this never surfaced. The fix (`c60fc10`, test-only, +100/−15) replaces the Moq stub with a production-faithful shared in-memory `ICacheService` (real SetAsync/GetAsync/RemoveAsync round-trip, production key shapes), captures both race outcomes symmetrically, and adds a stronger assertion: any faulting outcome must be the honest F4 `OFFLINE_SYNC_CONCURRENT_DUPLICATE` `DomainException` — never any other failure mode. The strengthened test would have caught BOTH fixture defects before CI. **Re-verified: Backend Tests + Backend Integration (Postgres) jobs green on `c60fc10` (runs #684, #685); local semantics suite 19/19; local full suite 1254/0/40.**

### 6.2 The three owner decisions (unchanged, now with precise code anchors)

| Decision | Current behavior (verified in code this session) | Alternatives / impact |
|---|---|---|
| **Ordering semantics offline** | `OfflineHandlers.cs:780–804`: MultipleSelect/Ordering/Clinical/ImageBased/Interactive graded by exact SET equality (order-insensitive). Online exams exclude Ordering entirely; online practice grades it single-option. There is no platform-wide ordering semantics to be consistent with. | (a) Accept set semantics (current — answerable, honestly graded as a set); (b) add an OrderingJson payload + ordered capture + sequence grading (a product change touching serializer, both clients, and grading). |
| **Local unsubmitted answers on revocation** | `OfflineRuntimeCoordinator.kt:280`: a confirmed revocation invalidates the package (content AND pending answers deleted — honest, visible, unrecoverable). | (a) Keep deletion (current — simplest, honest); (b) tombstone (keep but lock, read-only); (c) upload-then-discard (sync answers first, then wipe — keeps grades for the student, more complex, needs server policy). |
| **Unfetchable images/attachments** | Counted per question + package-level incompleteness banner on all three surfaces; package still issues; never labeled complete. | The owner's stated rule is implemented to the letter; what remains is a written exception/confirmation if any image class should be treated as OPTIONAL (suppressing the banner) or REQUIRED (failing the package). |

No silent product change was made to any of the three — they are announced blockers, per the task's rules.

---

## 7. Quota accounting and concurrency evidence (re-verified this session)

- **Value:** `CachePolicy.MAX_CACHE_BYTES = 10_737_418_240` (binary 10 GiB) — re-read in code; asserted in `CacheQuotaTest`, `MediaCacheServiceTest`, `SharedQuotaLedgerTest` (all green in run #30).
- **Semantics:** ONE combined seam (`offlineCombinedUsedBytes`) walks the three store directories, excluding in-flight staging (ledger territory); TTL-cached (2 s) so the ledger's lock stays arithmetic-only.
- **Write-time enforcement:** `SharedQuotaLedger` (single lock; re-verified in code this session): `begin` (disk floor) → `grow` (used + ALL live reservations + delta ≤ cap, and disk floor) → `release` (idempotent, every exit path). Known-length transfers reserve before the first byte; media/course sinks re-check every 1 MiB (unknown length covered); packages reserve 128 MiB headroom + post-persist exact check.
- **Replacement atomicity:** aside-then-rename in `KeystoreSecureFile.commit` (restore-on-failure, sole-copy guard, parent-dir fsync) + `EncryptedChunkedFileStore.finish` + the startup orphan sweeper (60 s grace). A crash at any point leaves either the old or the new object recoverable — the old object is never destroyed by the replacement itself.
- **No auto-eviction of packages; no auto-delete on quota failure** — only the fresh object is refused/removed; LRU eviction applies to media and chunked episodes only (owner-approved).

---

## 8. Device matrix and physical-device evidence

| Surface | API 29 emulator (CI) | API 35 emulator (CI) | Physical device |
|---|---|---|---|
| Android Quality Gate (JVM+lint+APKs) | ✓ on `c60fc10` (#30) | ✓ (same) | n/a |
| Connected instrumentation (playback probes, store round-trips, OAEP, **F12 anchor persistence**) | ✓ on `c60fc10` (#338, 12/12 steps) — also on `cdc0985` (#336, #337) | ✓ (same runs) | **ABSENT — release blocker (owner-side)** |
| Full CI/CD pipeline (backend, frontend, Postgres integration, security, Lighthouse) | ✓ on `c60fc10` (#684, #685) | same | n/a |

The playback instrumentation proves prepare/play/seek/pause through the encrypted chunk store on the emulators; it does **not** prove real video-surface rendering or speaker output. **No physical device exists in this environment — physical-device AV evidence remains an explicit release blocker.** Cleartext remains disabled; the loopback server is gone.

---

## 9. Push, PR, and merge status (this session's actual actions)

- **Secure channel:** the owner-provided fine-grained PAT, stored in a mode-600 credential file OUTSIDE the repo (`.sec/`, never committed, never echoed in logs or commands; scanned for afterwards — zero matches in the tree, the diff, and commit payloads). Git credential-helper store; identity verified (`laith20218`, repo admin/push).
- **Pushed (normal, non-force, new branch names only):** 12 branches at ~14:38 UTC; remote SHAs verified byte-identical. The fix commit later moved the integration branch HEAD `cdc0985 → c60fc10` (fast-forward push, verified). **No force-push, no deletion, no `main` modification, no deploy, no signing.**
- **PR [#230](https://github.com/laith20218/cms-platform-manus/pull/230)** created (`test/android-quality-first-closure` → `main`) with the merge gates stated in its body; its checks are the green runs above. **NOT merged.**
- **Merge conditions assessment (the task's four gates):**
  1. *Every required check green on the exact integrated SHA* — **MET** (§3: all three workflows, both event types, on `c60fc10`).
  2. *No remaining Critical/High issue* — **MET at code level** (all Critical/High findings fixed with regression tests; the independent review's Critical/High/Medium findings resolved; CI green).
  3. *Owner product decisions resolved* — **NOT MET** (the three decisions in §6.2).
  4. *Required device tests available, or their absence explicitly declared as blocking* — emulator matrix green on the final SHA; **physical-device evidence absent and declared a release blocker**.
- **Decision: NO-GO for merge (gates 3 stands in the way — an owner decision, not a code gap). NO-GO for release (physical-device evidence + §10 owner steps).** Nothing was deployed, signed, or published.

---

## 10. Remaining owner-side / manual tasks

1. **The three product decisions in §6.2** (Ordering semantics; revocation's pending-answer policy; the omitted-image policy confirmation). Until they are made, merging PR #230 contradicts the task's own gate 3.
2. **Physical-device evidence:** audible playback + video surface (Android 10/API 29+ and one newer API); the F12 anchor tests after a real reboot; storage behavior after a device restart (the sweeper's recovery paths).
3. **Owner-only release steps (never performed here):** production endpoint/public verification-key configuration; manual signed-APK assembly (Android Studio final build) and testing the actual final file before distribution; privacy/legal review of the inline-image caps and the data-at-rest model; final release approval.
4. **Optional hardening backlog (documented, not blocking):** envelope `wrapVersion`; action SHA pinning unification; iframe-origin bridge granularity; HTTP-level exam-only integration test; NuGet vulnerability gate; Android dependency SBOM/OSV scanning; `FetchImageBytesAsync` real-implementation unit tests; rich-text (textHtml) rendering in offline surfaces (currently plain-text degradation); the 5 stale "5 GiB" doc comments.

---

## 11. Truthfulness statement

Every number above was produced this session (or re-verified against the artifact) on the cited SHAs: the CI table cites run IDs and links verified live via the GitHub API; the local suite numbers were re-run or re-counted from the result XML; every "fixed" claim has a commit SHA on GitHub and a test that fails against the bug. What is NOT claimed: "fully complete", "production ready", "safe to release". The first push failed a CI job and the failure is documented in §6.1 with its root cause and the fix SHA — nothing was re-run, retried, weakened, or hidden. The F3 content requirement is implemented to the letter of the omission policy; the merge stays NO-GO pending the three owner decisions; the release stays NO-GO pending physical-device evidence and the owner-only release steps.
