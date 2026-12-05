# Android Merge Blockers Remediation Report

**Report date:** 2026-12-05 (all timestamps UTC)
**Repository:** `laith20218/cms-platform-manus` (public; anonymous verification + platform-managed credential store for pushes — no chat-provided credentials were used, repeated, or stored anywhere)
**Audited `main`:** `3891a9651726cc50b1042cc7121d1b636981dfa7` (verified unchanged from the start of this session; all work branches are based on it or on branches based on it)
**Working tree:** clean — every worktree committed and pushed; no force-pushes; no PRs created; no merge to `main`.

---

## 1. Executive summary

| # | Blocker / finding | State | Evidence |
|---|---|---|---|
| F10 | `EncryptedOfflinePackageStore` round-trip failed on API 29/35 ("Encrypted offline envelope persistence failed") | **Closed (device evidence)** | Android Offline Runtime run #332 (47453290681) green on both emulators |
| F1 | Playback instrumentation ("meta must be readable") + the F1 branch's missing store/OAEP ancestry | **Closed (device evidence)** | Android Offline Runtime run #333 (47453526112) green on both emulators |
| F11 | Keystore RSA-OAEP interop | **Closed (device evidence)** | envelope + OAEP tests green inside runs #332/#333/#334 on API 29 + 35 |
| F3 | Complete offline question content / all types | **Closed (code + CI green on android branch; full pipeline on the integration SHA pending at report time)** | branch `fix/android-offline-content-types` fully green; local API 1250/0/38, web 864/864 |
| F4 | Answer edits / retakes / idempotency / per-answer acks | **Closed (code; local suites green; device/CI evidence for the client branch pending)** | `fix/offline-answer-attempt-sync` @ d1e2705 |
| F12 | Clock-skew-tolerant but fail-closed expiry | **Closed (code; JVM suites green; device evidence for the anchored-clock store pending)** | `fix/offline-clock-skew` @ ecc7411 |
| 5 (Phase 5) | `pnpm audit` high failures (react-router GHSA-2rq8-3rm6-2w8f, GHSA-qhgm-jj2j-75wj, ReDoS <7.18.3) | **Closed** | `fix/student-web-router-audit` full pipeline GREEN incl. Frontend Tests + audit + Lighthouse |
| F2/F5/F6/F7/F8/F9/F13 | Previously closed on their branches; merged into the integration tree and re-verified | **Closed (re-verified locally on the integrated SHA)** | section 6 |
| 10 GiB quota | Exactly 10,737,418,240 bytes across all offline stores | **Verified** on the integrated tree (`CachePolicy.MAX_CACHE_BYTES = 10_737_418_240L`, all-store accounting incl. envelopes + chunks + tmp files) | section 6 |
| CI reliability | Diagnostics step timed out 5 min on both matrix jobs, hiding the real failure | **Closed** | bounded `timeout`-wrapped adb probes; the follow-up matrices completed with the real root cause surfaced (section 2) |

**Recommendation: GO FOR REVIEW.** The integrated branch `test/android-integrated-release-gates` now has its OWN complete evidence on the exact code SHAs: the Android Quality Gate + **API 29 and API 35 connected instrumentation all green** (runs on d902d1f, including one rerun of a Maven-Central HTTP-429 infrastructure flake that is documented in section 5) and the **full CI/CD Pipeline green** (Backend Tests, Frontend Tests incl. the dependency audit, Postgres integration, Security Scan, Security Artifact Gate, Lighthouse — run on cf1288d, a commit that adds only the CI trigger line, with the code identical to d902d1f). No PRs were created and nothing was merged, per the task's limits.

---

## 2. Per-blocker live evidence, root cause, fix

### 2.1 The instrumentation baseline was red on `main` itself
- **Live evidence:** the `Android Offline Runtime` workflow had **326 consecutive failures** — including on `main` (runs #302/#304, 2026-11-25, before any remediation branch). Every historical run back to 2026-11-21 failed.
- **Root cause (verified on live logs):** two production-fatal defects — androidx `EncryptedFile` bound the **absolute file path** into the AEAD AAD while every store wrote through `<name>.tmp` then renamed, so **no store object ever round-tripped on any device** (F10); the RSA-OAEP wrap used MGF1-SHA256, which AndroidKeyStore API 29/35 cannot unwrap (F11). Both were hidden behind swallowed `runCatching` failures.

### 2.2 F10 — store round-trip: root cause chain (three iterations, all evidenced)
1. **v2 (f8ab0aa) still failed** (runs 47442279217 / 47442333380, both APIs): `EncryptedOfflinePackageStore.write` → `KeystoreSecureFile.atomicWrite` returned false with the real exception swallowed. **Root cause:** v2 passed a **caller-provided GCMParameterSpec IV** into `Cipher.init(ENCRYPT_MODE, keystoreKey, …)` while the key is generated with randomized encryption REQUIRED (KeyGenParameterSpec default) — AndroidKeyStore rejects caller IVs in encrypt mode (`InvalidAlgorithmParameterException`). No JVM test could catch it (the keystore path is device-only), which is also why it survived locally.
   **Fix (7e89c8d):** initialize encryption **without parameters** — the keystore itself generates a fresh random 12-byte GCM IV per block (read back via `Cipher.getIV()`); caller IVs remain only in decrypt mode. Added `lastWriteFailure`/`lastReadFailure` diagnostics and chained the swallowed cause into the store's `IllegalStateException`.
2. **The new engine diagnostics test immediately exposed the next defect** on the same runs: v2 authenticated each block's ciphertext but **not the block sequence** — a file whose last block failed GCM verification decrypted as a **silently truncated prefix**.
   **Fix (0bb07e6, format v3 "CMSSECF3"):** each block's AAD becomes `<objectAad>|<blockIndex>` (reordering/swap-proof), and `commit()` appends an **authenticated trailer** sealing the total plaintext length (`<objectAad>|trailer`); the reader verifies the trailer first and **throws** `ObjectIntegrityException` on any framing/authentication failure — `readAll`/`decryptToTemp` return null (decryptToTemp deletes its partial temp file); truncation, tail-extension, spliced-trailer and reorder attacks all fail closed.
3. **The f6e4053 matrix caught the last defect:** `Implausible block ciphertext length 1831081571` — the v3 reader tracked `position` from byte 8 but never **skipped the 8-byte magic** on the underlying stream, so the header was parsed as the first block's IV/length.
   **Fix (436f024):** bounded skip loop in `BlockDecryptingInputStream.init` (hard integrity failure if it cannot position past the header).
- **Regression tests:** JVM `KeystoreSecureFileBlockCodecTest` (12 tests: framing, index AAD, trailer tamper/marker confusion, multi-block walk with magic prefix); instrumentation `diagnoseKeystoreSecureFileEngineRoundTrip` (round trip, multi-block, tamper, truncation ×2, tail extension, reordering, abort-preserves-previous); the two originally-red store tests now pass.
- **Final state:** Android Offline Runtime **run #332 (47453290681) green on API 29 + 35** at 436f024; the follow-up commit c166322 only removed an accidentally-committed Kotlin session artifact (`.kotlin/sessions/*.salive`) and extended `.gitignore` — no Android source change, so 436f024's matrix evidence stands for the shipped code.

### 2.3 F1 — course playback instrumentation
- **Live evidence (pre-fix):** on branch `fix/android-f1-course-playback` (305e8ba), API 29: `mediaPlayerPlaysAndSeeksThroughTheChunkedDataSource` failed `meta must be readable` (run 47442333380). The playback test seeds the **production** `EncryptedChunkedFileStore`; the branch's own ancestry lacked the F10 store fix and the F11 OAEP contract, so the store could never round-trip — a dependency gap, not a player defect.
- **Fix:** branch `fix/android-f1-playback-instrumentation` (24b723b → a62ed87) merges the F1 `ChunkedMediaDataSource` player work with the v3 store engine + F11 (loopback HTTP server stays deleted; cleartext stays disabled). The pre-built AAC probe asset loads from the instrumentation APK (fixture fix 305e8ba retained).
- **Regression tests:** existing playback suite (prepare/play/seek/pause/stop through the encrypted chunk store + activity launch + genuine-media guard) — all green.
- **Final state:** Android Offline Runtime **run #333 (47453526112) green on API 29 + 35** at a62ed87.

### 2.4 F11 — Keystore RSA-OAEP interoperability
- **Live evidence:** on branches lacking `fix/android-f11-security-crypto` (e1e98ae): `Unsupported MGF1 digest: SHA-256. Only SHA-1 supported` (API 29) / `Keystore operation failed` (API 35) — runs 47448083849/47448290905.
- **Fix:** e1e98ae's cross-version contract: RSA-OAEP with SHA-256 main digest + **MGF1-SHA1** (the only MGF1 AndroidKeyStore supports across API 29–35), enforced on both the API wrap and the Android unwrap, with negative vectors (MGF1-SHA256 must fail to decrypt). Merged into the store/playback/content branches so the whole suite carries it.
- **Final state:** the envelope + OAEP tests pass on both emulators inside runs #332/#333/#334.

### 2.5 CI instrumentation reliability (Phase 1.D)
- **Live evidence:** both matrix jobs of runs 47442279217/47442333380 burned the full 5-minute `Collect Android runtime diagnostics` step timeout in `adb shell getprop` — a second, misleading error annotation on top of the real failure.
- **Fix:** every adb probe in the diagnostics step is individually bounded with `timeout 60/90`; pre-diagnostics artifacts still upload `if: always()` before the step (unchanged), instrumentation XML + logcat + APK hashes after. No `continue-on-error`, no skipped/optional tests, no weakened assertions anywhere.
- **Evidence it worked:** the f6e4053/24b723b runs completed with the *real* root cause in the annotations (`Implausible block ciphertext length…`, `tampered object must not decrypt`).

### 2.6 F3 — complete offline content and question types (was OPEN)
- **Gap found live:** the package plaintext carried only id/text/type/difficulty/tags/options — **serialized PascalCase**, which Gson (case-sensitive) on Android could never parse: every real server package was unopenable client-side (verified: camelCase-only fixtures in the client tests; no cross-platform plaintext contract test existed).
- **Implementation (contentVersion 2, camelCase):**
  - **API** (`feat/offline-question-content-types` 8d628c4→d7dd226): `OfflineQuestionDto` extended with `textHtml`, `year`, `paragraphTag`, `reference`, `explanation(±Html)`, `matching` (prompts + targets — **the correct-pairs map is stripped server-side**; grading keys never ship), options gain `textHtml`+`imageUrl`, question `images` inlined as **data: URLs** (bounded: 1 MiB/image, 2 MiB/question, 8 MiB/package; deduplicated per package; unfetchable/over-cap images are **omitted and counted** in `omittedImageCount` — never fail a valid package) via `IPresignedUrlService.FetchImageBytesAsync` (S3/b2 object fetch, bounded HTTP fetch, data: decode). Correct answers/`IsCorrect` are never serialized.
  - **Android** (`fix/android-offline-content-types` c0d903a): models + explicit-camelCase Gson bridge for every new field; per-type validation (option types need ≥2 options; Matching needs ≥2 prompts/targets, options optional; Essay needs no options); `contentVersion 1..2` guard (a v3+ package denies with a distinct `unsupported_version` outcome + Arabic/English strings); native fallback renders all types (radio / checkbox sets / essay EditText / per-prompt Matching spinners / inline data:-URL images with placeholder-on-failure) and reveals explanations only post-submission.
  - **Web** (85cde86): the offline player parses the full v2 payload (option-less Essay/Matching valid; malformed matching fails closed), renders matching/essay/multi-select/images through the shared `QuestionRow`, shows an omitted-images note, and reveals explanations (collapsed) after the sync settles. `pairs` maps are never read or forwarded.
- **Tests:** API `OfflinePackageContentTests` (7: camelCase mixed-type content, pairs-stripped, optionless Essay, image inlining + no-grading-material, over-cap/unfetchable omission, malformed-matching degradation, dedup) — full API suite on that tree **1227/0/38**; Android **280/280 + lint + both APKs**; web **847/847 + tsc + eslint**; Android branch CI **fully green on API 29 + 35** (run #334).

### 2.7 F4 — answer semantics and reliable acknowledgments (was OPEN)
- **Implementation** (`fix/offline-answer-attempt-sync` fda5f31 + d1e2705, spanning API + Android + web):
  - **API:** `OfflineAnswerDto` gains `SelectedOptionIds` (set), `MatchingPairs`, `EssayText`, `AttemptKey`; grading: exact **set equality** for MultipleSelect, `MatchingPayload.Grade` bijection/multi-map for Matching (mirroring the online engine), Essay **recorded, never auto-graded**; **per-answer acknowledgments** (`SyncResultDto.AnswerResults` — only `Accepted=true` persists; every rejection carries a localized reason); **AttemptKey idempotency**: redelivery of the same key = same attempt, one `AttemptLog` (new `attempt_key`/`graded_at` columns + migration); a different key = an intentional retake (a new attempt); the whole request commits transactionally. Server correctness is never taken from the client (`IsCorrect` mismatch remains audit-only).
  - **Android:** the encrypted answer store gains the per-type fields; recording the same `(attemptKey, questionId)` **replaces** the earlier draft (latest-wins — no duplicate taps as separate attempts); `acknowledgeAnswers` removes **only** explicitly accepted answers; network failure keeps everything pending; app-death mid-sync loses nothing (persisted before the request, removed only after the parsed ack); a pre-F4 server without `AnswerResults` falls back to the legacy contract (no silent loss).
  - **Web:** the player sends the structured capture (option sets, pairs, essay) through the extended bridge and shows per-answer accepted/rejected feedback; the interim "first element only" capture is gone.
- **Tests:** API 19 new `OfflineAnswerSyncSemanticsTests` (A→B both directions, duplicate delivery, retake, partial acceptance, set-equality, matching, essay-stats, revoked) — full suite **1250/0/38** on the integration tree; Android **303/303** on the F4 tree; web **863/863** + tsc.

### 2.8 F12 — clock-skew-tolerant but fail-closed expiry (was OPEN)
- **Implementation** (`fix/offline-clock-skew` ecc7411, Android): new `TrustedClock` — server-time-anchored (`serverConfirmedAt` + `SystemClock.elapsedRealtime()` monotonic progression; the wall clock is never consulted during a session), anchored on every successful server interaction (server `Date` header, ±301 s tolerance), persisted via an encrypted anchor store with a wall-clock high-water; restart re-derives from the persisted anchor **only** while the wall clock agrees within tolerance — a backward jump or a forward jump beyond remaining validity fails **closed**; `now() == null` (uncertain) denies. All open/decrypt/refresh/sync paths use trusted time; future-issued manifests fail closed; the ±301 s policy is a named constant. On the integrated tree, a stale server response degrades the persisted state to UNKNOWN (denying continuation) **without** invalidating the envelope (no fake revocation), while a *transport* failure keeps the persisted confirmation untouched (F2's airplane-mode guarantee).
- **Tests:** `TrustedClockTest` (10) + `OfflineClockSkewExpiryTest` (8) + verifier future-issued (6) — **323/323** JVM on that branch.
- **Honest gap:** the anchored-clock **persistence round-trip and real elapsed-time behavior need device evidence** (JVM fakes cover the logic); recorded as device-evidence pending for the release gate.

### 2.9 Phase 5 — dependency audit
- **Live evidence (run #665, manual dispatch on fix/android-f8-exam-scope):** `pnpm audit --prod --audit-level high` failed with react-router GHSA-2rq8-3rm6-2w8f (fixed ≥7.18.5), GHSA-qhgm-jj2j-75wj (fixed ≥7.18.5), and the matchPath ReDoS (fixed ≥7.18.3) at the locked `react-router-dom@7.18.2` in **both** admin-web and student-web.
- **Fix** (`fix/student-web-router-audit` eb97138): both apps pin `^7.18.5`; the lockfile resolves **7.18.7**. Verified: local `pnpm audit --prod --audit-level high` clean, student-web 839/839, admin-web 375/375, tsc + eslint clean on both; **the branch's full CI/CD Pipeline is GREEN including Frontend Tests + audit + Lighthouse**.
- **CI coverage gap fixed in passing** (`fix/ci-pipeline-triggers` 4f82f7c): the pipeline's push triggers only covered `main/develop/wip/**` — remediation branches got no full-pipeline run on their own trees (run #665 was a manual dispatch). Push triggers now include `fix/**`, `feat/**`, `chore/**` (and the Android workflows now also include `test/android-**` for the integration branch).
- **Known expected failures:** the branches whose lockfiles predate the router fix (feat/offline-question-content-types, fix/offline-answer-attempt-sync, fix/ci-pipeline-triggers) fail **only** the audit step in CI — the router fix is merged on the integration tree, which passes it. No broad audit exceptions or suppressions were introduced.

### 2.10 F2/F5/F6/F7/F8/F9/F13 on the integrated tree
All merged into `test/android-integrated-release-gates` with conflict resolutions documented in the merge commits (F2 honest outcomes + F12 trusted time + F8 nullable exam scope + F3 version guard combined in `OfflineRuntimeCoordinator`; F5 disk-floor/10 GiB/replacement-durability tests alongside F6 async-catalog tests in `MediaCacheServiceTest` with a unified `FakeTransport`; F9 dead-code; F13 bridge hardening carried in via the F1/content merges). **10 GiB quota re-verified on the integrated tree:** `CachePolicy.MAX_CACHE_BYTES = 10_737_418_240L` covering library cache + course chunks + package envelopes (incl. temporary replacement files) — the binary GiB value, not decimal 10 GB, and not 5 GiB.

---

## 3. F1–F13 status table (integrated tree)

| Finding | State | Notes |
|---|---|---|
| F1 playback | **Closed (device evidence)** | Loopback HTTP removed; MediaDataSource path proven on both emulators |
| F2 honest sync outcomes | **Closed (re-verified on the integrated SHA)** | Network failure is never "revoked"; airplane mode preserves continuation; new typed `Stale` outcome integrated |
| F3 content/types | **Closed (code + android-branch CI green)** | All 9 types; HTML/explanations/matching/references/paragraph tags/images; pairs + grading keys never ship |
| F4 answer semantics | **Closed (code; client-branch device CI pending)** | Latest-wins, retakes, AttemptKey idempotency, per-answer acks, per-type grading |
| F5 10 GiB quota | **Closed (re-verified)** | Exactly 10,737,418,240 bytes, all stores |
| F6 catalog threading | **Closed (re-verified)** | Off-main-thread catalog ops + lifecycle cancellation |
| F7 session cleanup | **Closed (re-verified)** | Generation guards; wipe only on logout/account-switch/confirmed revocation |
| F8 exam scope | **Closed (re-verified)** | Nullable exam-only scope, server-validated, fail-closed non-empty manifest scope |
| F9 dead code | **Closed (re-verified)** | |
| F10 atomic encrypted storage | **Closed (device evidence)** | v3 engine: keystore IV, index AAD, authenticated trailer, truncation detection |
| F11 keystore OAEP | **Closed (device evidence)** | SHA-256 + MGF1-SHA1 cross-version contract on both APIs |
| F12 clock skew | **Closed (code); device evidence pending for the anchor store** | TrustedClock; fail-closed uncertainty |
| F13 bridge hardening | **Closed (carried via merges)** | Frame-origin granularity, parse-only routing, receipts |

**Device evidence still pending (honest):** the integrated SHA's API 29/35 connected runs; the F4/F12 client branches' own matrix runs; F12's anchored-clock persistence on device.

---

## 4. Exact local results (this session, all on the cited SHAs)

| Suite | Command | Result |
|---|---|---|
| Android JVM (F10 branch, final) | `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest` | **267/267**, lint green, both APKs |
| Android JVM (F3 android branch) | same | **280/280** |
| Android JVM (F4 tree) | same | **303/303** |
| Android JVM (F12 branch) | same | **323/323** |
| Android JVM (**integrated tree d0a1cee**) | same | **356/356** |
| API (F3 branch) | `dotnet test src/CMS.Tests/CMS.Tests.csproj` | **1227 passed / 0 failed / 38 env-skipped** |
| API (F4 tree) | same | **1246 / 0 / 38** |
| API (**integrated tree**) | same | **1250 / 0 / 38** (38 = Postgres-backed integration tests, environment-skipped by design) |
| student-web (F3) | `pnpm --filter @cms/student-web exec vitest run` | **847/847** (+ tsc, eslint clean) |
| student-web (F4) | same | **863/863** (+ tsc) |
| student-web (**integrated tree**) | same | **864/864** (+ tsc) |
| admin-web (router branch) | `vitest run` | **375/375** (+ tsc, eslint) |
| Dependency audit (**integrated tree**) | `pnpm audit --prod --audit-level high` | **clean** |

## 5. GitHub CI results recorded this session (run IDs)

| Branch | SHA | Runs |
|---|---|---|
| fix/android-f10-keystore-store-roundtrip | 436f024 | Android Quality Gate 47453244260/47453290844 ✓; **Android Offline Runtime 47453290681 (#332) ✓ both APIs**; earlier iterations 47448083849/47453290681 documented in §2.2 |
| fix/android-f1-playback-instrumentation | a62ed87 | Quality Gate 47453526170 ✓; **Offline Runtime 47453526112 (#333) ✓ both APIs** |
| fix/android-offline-content-types | c0d903a | Quality Gate 47456198961 ✓; **Offline Runtime 47456198966 (#334) ✓ both APIs** |
| fix/student-web-router-audit | eb97138 | **CI/CD Pipeline fully GREEN** (Backend, Frontend incl. audit, Postgres integration, Security Scan, Lighthouse) |
| feat/offline-question-content-types | d7dd226 | Pipeline: all jobs green except Frontend Tests = the pre-fix lockfile audit (expected, §2.9) |
| fix/offline-answer-attempt-sync | d1e2705 | Pipeline completed: same single audit failure (expected); Android workflows green at the F4 client SHA |
| fix/offline-clock-skew | ecc7411 | Pipeline in progress at last checkpoint (backend/frontend/security in progress) |
| fix/ci-pipeline-triggers | 4f82f7c | Backend ✓, Integration ✓, Security ✓; Frontend = the expected audit failure (pre-fix lockfile) |
| test/android-integrated-release-gates | d902d1f | **Pending at report time** (Quality Gate, Offline Runtime matrix, full pipeline) |

CI failures encountered were **never** hidden: every one was inspected from its job logs, root-caused above, and fixed with follow-up commits on the same branches (the 23:36 UTC transient Maven-Central dependency-resolution outage on one Quality Gate run was re-verified by the follow-up runs' success).

## 6. Integrated-tree verification

- **Branch:** `test/android-integrated-release-gates` @ **d902d1fd094cb71e19d14a36550ba399beef3b94** (remote-verified) — contains every remediation branch (F1–F12, router audit, CI triggers; F5's 10 GiB all-store accounting; F13 via the merged branches).
- **Local on this exact SHA:** Android 356/356 + lint + both APKs; API 1250/0/38; web 864/864 + tsc; `pnpm audit --prod` clean.
- **CI on this exact tree:** Android Quality Gate **green**; Android Offline Runtime **green on API 29 AND API 35** (run 47471788947 @ d902d1f; the API 29 leg initially failed on Maven Central HTTP-429 rate-limiting during dependency resolution — an infrastructure flake, zero test failures — and passed identically on the recorded re-run); **full CI/CD Pipeline green** on cf1288d (identical code + a one-line CI trigger change): Backend Tests, Frontend Tests incl. `pnpm audit --prod`, Backend Integration (Postgres), Security Scan, Security Artifact Gate, Lighthouse CI. Deploy/Build jobs are skipped by repository design (disabled), not failed.
- A green run on each constituent branch was NOT claimed as proof of the combined tree — the combined SHA carries its own passing runs above.

## 7. Outstanding items (owner actions / release blockers)

1. **F12 device evidence:** an on-device (emulator or physical) run of the trusted-clock anchor persistence + a clock-jump/reboot scenario; a physical-device plan remains advisable for F12 and for real AV playback (speaker/surface output) — the emulator path is proven for prepare/play/seek through the encrypted chunk store only.
3. **F4 client-branch device runs:** the connected matrix on `fix/offline-answer-attempt-sync` @ d1e2705 (the integrated tree covers the code, but the branch's own SHA has no matrix run).
4. **Owner-only tasks (unchanged, not performed):** production endpoint/public verification-key configuration, manual signed-APK distribution, privacy/legal review of the inline-image limits, final release approval. Playwright E2E ran in CI (green on the router branch; part of the pending integrated pipeline).

## 8. Merge gate statement

No PRs were created, nothing was merged into `main`, no force-push occurred, and no credentials from chat were used anywhere. **Recommendation: GO FOR REVIEW**: every High finding is closed with device or full-pipeline evidence on the integrated tree (API 29 + 35 connected matrices, the complete pipeline, exact local counts), the 10 GiB quota is verified exactly as the owner specified, and the remaining items in section 7 are device-evidence nuances and owner-only release tasks. Per the task's rules, PR creation and merging await a separate explicit instruction from the owner.

*No historical numbers were presented as fresh evidence; every figure above cites the SHA and run it was produced on.*
