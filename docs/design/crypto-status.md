# Cryptography status & PQC gap assessment

Snapshot as of **2026-12-05**, from a read-only review of the repository (code, Terraform,
CI, docs) plus TLS handshakes against one deployed instance and the AWS endpoints it uses
(OpenSSL 4.1.0, `s_client`). Nothing was changed or built. Paths are relative to the
repository root. *Inferred* marks a library or provider default rather than something seen
in the tree or on the wire; *live* marks a handshake observation on 2026-12-05.

Guidance assessed against:

- **US EO 14412**: PQC key establishment by 2030-12-31, signatures by 2031-12-31, for
  federal systems.
- **NSA PP-26-4956**: TLS 1.3 with RFC 10024 hybrids; CNSA 1.0 as interim, CNSA 2.0 as
  target; RSA-2048 for legacy only.
- **Chrome Root Program**: from **2027-03-15**, any **P-256 CA** in a public TLS chain is
  rejected.
- **Dec 2026 subexponential ECDLP result**: long-lived 256-bit ECC keys first. The
  attack does not touch RSA.
- **Hybrid, not standalone**: PQC is combined with classical algorithms unless a mandate
  requires otherwise.

Ratings: ✅ target · 🟡 interim · 🟠 at risk · 🔴 broken / deadline-breaking.

## 1. Executive summary

- **Bulk data is already quantum-safe.** All objects use AES-256-GCM; DEKs use AES-KW-256.
  Three of the four master-key routes are symmetric-only. There is no finite-field DH, no
  DSA and nothing broken anywhere.
- **Chrome P-256 CA cutoff (2027-03-15): ready.** The live chain is
  `RSA-2048 leaf ← Amazon RSA 2048 M04 ← Amazon Root CA 1 ← Starfield G2`, with no P-256
  CA. The only way to break this is to set ACM `key_algorithm = "EC_prime256v1"`, which
  would chain to Amazon Root CA 3, a P-256 root (*inferred*). Pin the key algorithm so
  that can't happen (P1).
- **Gap 1: the Android device route uses a long-lived, static P-256 Keystore key**
  (ECDH-ES, `EcdhEs.kt:36`). It is the only public-key step guarding the master key,
  which protects decades of photos. The public key never leaves the device, which limits
  harvest-now-decrypt-later exposure. Only the device ever wraps to its own key, so a
  hardware-backed AES-256 Keystore key can replace it outright.
- **Gap 2: Cognito's sign-in endpoint is classical-only** (*live*: X25519, and it refuses
  hybrid-only offers). Password sign-ins (`CognitoAuthClient.kt:67-73`) cross that link.
  CloudFront and S3 do negotiate X25519MLKEM768 (*live*). Whether the Android client
  offers the hybrid group is still unverified.
- **Gap 3: every signature is classical and vendor-held:** RSA-2048 certificates and JWT
  issuer, ES256 passkeys, and an RSA-2048 Play upload key valid to ~2053. These are RSA
  and are not hit by the ECDLP result, so they belong on the 2031 track.
- **EO 14412 deadlines** apply to federal systems, not this self-hosted app, so they serve
  as benchmarks here. Key establishment can be done well before 2030, since the device
  route is in-repo M effort and Cognito is a vendor ask. Signatures by 2031 depend on AWS,
  Google and the WebAuthn ecosystem.

## 2. Inventory

| Component | Purpose | Algorithm & params | Library & version | Where | Rating | Notes |
|---|---|---|---|---|---|---|
| **Public TLS cert (instance domain)** | sig | Leaf RSA-2048 / SHA-256; chain `Amazon RSA 2048 M04` ← `Amazon Root CA 1` ← `Starfield Services Root CA G2`, all RSA-2048 (*live*). Leaf `notAfter` 2027-03-11, auto-renewed by ACM | ACM (`key_algorithm` unset → `RSA_2048`, *inferred* provider default) | `terraform/cloudfront.tf:17-25` | 🟠 (Chrome-OK) | No P-256 CA, so the Chrome cutoff is met. RSA-2048 is "legacy only" per NSA. ACM picks the intermediate at random within the key family, so the renewal chain can't be predicted, only re-checked. |
| Viewer TLS (CloudFront) | KEX | Min policy `TLSv1.2_2021`. *Live*: TLS 1.3 negotiates **X25519MLKEM768** or **SecP256r1MLKEM768**; **SecP384r1MLKEM1024 is refused**; classical X25519/P-384 are accepted when the client offers no hybrid; TLS 1.2 ECDHE-X25519-RSA-AES128-GCM is accepted; no DHE | CloudFront | `cloudfront.tf:222-226` | ✅ / 🟠 | Hybrid is available only to TLS 1.3 clients that offer it. TLS 1.2 fallback is pure-classical 256-bit ECC. Bulk cipher is AES-128-GCM (🟡). |
| CloudFront → API Gateway | KEX | `origin_ssl_protocols = ["TLSv1.2"]` | CloudFront | `cloudfront.tf:156` | 🟠 | AWS-internal hop. No AWS documentation of PQ to origins was found. |
| Direct `execute-api` endpoint | KEX | Default endpoint enabled (`disable_execute_api_endpoint` unset) | API Gateway HTTP API | `terraform/api.tf:42-44` | 🟠 | Lets a client bypass the CloudFront policy. Its PQ status wasn't probed (needs the deployed API ID). |
| **Cognito IDP endpoint** (`cognito-idp.<region>.amazonaws.com`) | KEX / sig | *Live*: TLS 1.3 **X25519 only; a hybrid-only offer fails the handshake.** Chain RSA-2048 (`Amazon RSA 2048 M04` ← Root CA 1 ← Starfield G2) | Cognito | called from `CognitoAuthClient.kt`; `tools/import-from-local/api_client.py:164-202` | 🟠 | Carries plaintext passwords (`PREFERRED_CHALLENGE=PASSWORD`) and refresh tokens. Vendor-blocked. |
| S3 regional endpoint (presigned PUT) | KEX | *Live*: **X25519MLKEM768**, chain RSA-2048 (`Amazon RSA 2048 M01` ← Root CA 1) | S3 | `src/core/s3.ts:53,68` | ✅ | Carries ciphertext only. |
| Object encryption, whole-object | enc | AES-256-GCM, 96-bit random IV, 128-bit tag, AAD bound | JCA `AES/GCM/NoPadding`; Py `cryptography==50.0.0` | `android/core/crypto/.../WholeObjectCipher.kt:17-25`; `tools/import-from-local/crypto_format.py:97` | ✅ | |
| Photo notes (added 2026-12-06) | enc | AES-256-GCM whole-object under the asset's DEK, AAD `archivist:1:<photoId>:n`, plaintext padded to 32-byte blocks to blur length | JCA `AES/GCM/NoPadding` | `android/core/crypto/.../NoteCodec.kt`; vectors 26-28 | ✅ | Decrypted only into memory for search; no new algorithm. |
| Object encryption, streaming | enc + KDF | Tink AES256_GCM_HKDF_1MB (HKDF-SHA256) | `tink-android 1.24.0`; Py `tink==1.16.1` | `StreamingCipher.kt`; `android/gradle/libs.versions.toml:13`; `crypto_format.py:121-142` | ✅ / 🟡 | HKDF-SHA256 is interim under CNSA 2.0. With 256-bit inputs it is not a quantum concern. |
| DEK / hash-secret wrapping | key wrap | AES-KW (RFC 3394), 256-bit KEK | BouncyCastle `bcprov-jdk18on 1.87` | `AesKw.kt:8-19`; `EnvelopeCrypto.kt:16`; `libs.versions.toml:14` | ✅ | |
| **Master key, Android device route** | KEX | ECDH-ES P-256 (ephemeral × **long-lived static Keystore key**) → HKDF-SHA256 → AES-KW; 300 s auth window | AndroidKeyStore + JCA | `EcdhEs.kt:36-89`; `DeviceKeystore.kt:68-73,125` | 🟠 | Long-lived 256-bit ECC outside any hybrid. The static public key is not stored server-side; the W# item carries only `epk` (`src/lambda/api/routes/keys.ts:53-57`). Only this device wraps to it (`EnrolmentRepository.kt:224,364`). |
| Master key, RSA-OAEP-256 route | key transport | RSA-OAEP SHA-256 / MGF1-SHA-256 | JCA | `RsaOaep.kt`; still accepted at `keys.ts:65` | 🟠 | Unused by v1, but still writable. Key size is not fixed by the spec. |
| Master key, web route | key wrap | AES-KW, non-extractable WebCrypto key | WebCrypto | `crypto-format.md` ("kind: device, web") | ✅ | Specified only; there is no web client yet. |
| Master key, passkey route | KDF | WebAuthn PRF (hmac-secret) → HKDF-SHA256 → AES-KW | Credential Manager `1.3.0`; BC | `Hkdf.kt`; `crypto-format.md` (passkey) | ✅ | Symmetric. |
| Master key, recovery route | KDF | Argon2id v1.3, m=64 MiB, t=3, p=1; 125-bit code | BC 1.87; `argon2-cffi==25.1.0` | `Argon2Kdf.kt:8-11`; `RecoveryCode.kt:16-18`; `tools/import-from-local/recovery_code.py:77-88` | ✅ | Not FIPS-listed. |
| Dedup `contentHash` | MAC | HMAC-SHA256 | JCA; Py `hmac` | `ContentHash.kt:16`; `crypto_format.py:180` | 🟡 | The `hmac-sha256:` prefix is the agility hook. |
| RNG | RNG | `SecureRandom`, `os.urandom` | platform | `EnvelopeCrypto.kt:9`; `MasterKey.kt:51`; `crypto_format.py:216` | ✅ | No `Math.random` in `src/`, `tools/` or `android/`. |
| Android local token store | enc | AES256-SIV / AES256-GCM under a Keystore AES key | `androidx.security:security-crypto 1.1.0` (deprecated) | `LocalStorageModule.kt:90-98` | ✅ | `allowBackup=false` (`AndroidManifest.xml:53`). |
| Presigned URLs / OAC | MAC | SigV4 (HMAC-SHA256), 15 min | `@aws-sdk/s3-request-presigner ^3.1177.0` | `src/core/s3.ts:53,68`; `cloudfront.tf:36-41` | 🟡 | |
| S3 / DynamoDB / tfstate at rest | enc | SSE-S3 AES256; DynamoDB AWS-owned key (*inferred* AES-256) | AWS | `terraform/s3.tf:44-51,137-144`; `wellknown.tf:25-32`; `dynamodb.tf:87-90`; `bootstrap/main.tf:75-80` | ✅ | Plaintext metadata (place, timestamps) is visible to AWS by design. |
| API JWTs | sig | Cognito RS256, RSA-2048 (*inferred* Cognito default); access 1 h, refresh 30 d | API GW JWT authorizer | `terraform/api.tf:84-93`; `cognito.tf:77-79` | 🟠 | Long-lived issuer key, but RSA, so unaffected by the ECDLP result. Optional Google IdP is also RS256 (`src/lambda/api/auth.ts:32`). |
| Password sign-in | — | `USER_AUTH` + `PASSWORD`: the password is sent inside TLS (not SRP) | Cognito | `CognitoAuthClient.kt:67-73`; `api_client.py:164-174`; `cognito.tf:44-46` | 🟠 | HNDL: the Cognito link is classical-only (*live*, above). |
| Passkeys | sig | WebAuthn, authenticator-chosen (ES256 dominant, *inferred*); UV `preferred` | Cognito + Credential Manager | `cognito.tf:50-53` | 🟠 | Long-lived 256-bit ECC user keys; public keys held by Cognito. Vendor/ecosystem. |
| Android upload key | sig | RSA-2048, validity 10000 days, PKCS12 in a CI secret | keytool / AGP 9.5.3 | `docs/ops/android-release-secrets.md:68`; `android/app/build.gradle.kts:39-46`; `.github/workflows/android-release.yml:93-98` | 🟠 | Valid to ~2053. The Play app-signing key type is not visible from the repo. |
| CI → AWS, automerge app | sig | GitHub OIDC (RS256, *inferred*); GitHub App RSA key in a secret | GitHub / IAM | `terraform/ci.tf:26,50-53`; `.github/workflows/backend-ci.yml:145,165`; `dependabot-automerge.yml:48-49` | 🟠 | Vendor. |
| Action pinning | hash | Git SHA-1 commit IDs | git / GitHub | `CLAUDE.md`; workflows | 🟡 | Used as identifiers, with collision detection on GitHub's side. Hygiene item only. |
| Lambda bundles / tags / AAB provenance | sig | **None** | — | no `code_signing_config` in `terraform/`; workflows | — | Nothing exists yet, so there is nothing to migrate. |
| DNSSEC | sig | Not configured | Route 53 | `terraform/dns.tf` | — | |
| Debug cleartext | — | localhost / 10.0.2.2 only, debug build only | — | `android/app/src/debug/res/xml/network_security_config.xml` | ✅ | |
| Conformance vectors | — | Fixed AES / RSA / P-256 test keys | — | `testdata/vectors/` | ✅ | Test fixtures by design (`crypto-format.md`), not secrets. |
| Committed secrets | — | None found (PEM/key files, AWS/GitHub/Google key patterns) | — | `.gitignore` excludes `private/` and `terraform.tfvars` | ✅ | |

**Not present anywhere:** finite-field DH (and no DHE suites offered, *live*), DSA,
EdDSA, secp256k1, pairing curves, SSH, IPsec, VPN or WireGuard config, a private CA,
mTLS, SAML, and any standalone ML-KEM/ML-DSA.

**Data lifetime:**

- **Photos, EXIF (including GPS) and photo notes:** decades. This is the top HNDL priority.
- **Plaintext place names and capture times:** a location history, also decades. It is
  protected only by TLS in transit and by AWS at rest.
- **Passwords:** until changed.
- **Refresh tokens:** 30 days. **JWTs:** 1 hour.

**Crypto agility is strong:**

- `cryptoVersion` is bound into every AAD.
- `wrapAlg`, `kdfParams`, `encChunkSize` and `encKeyId` are stored per item.
- `contentHash` values carry an algorithm prefix.

The hardcoded spots:

- P-256 at `EcdhEs.kt:36,107`.
- The closed `wrapAlg` set at `keys.ts:55,65` and `src/core/items.ts:306`.
- The spec's "no other algorithm in v1" rule.

A new `wrapAlg` needs a spec change, a server allow-list change and new vectors, but no
re-encryption.

## 3. Gaps and recommendations

### P0 (now; before 2026-12-15 where applicable)

There is no broken crypto, no exposed secret and no P-256 CA in any chain, and the
current ACM settings don't produce one. One check remains:

1. **Verify that the Android client offers X25519MLKEM768.**
   - **Why:** The server side is confirmed hybrid. If the app's platform TLS (Conscrypt
     via OkHttp 5.5.1) doesn't offer the group, every API call, including the plaintext
     location metadata, uses pure-classical X25519 (NSA PP-26-4956; HNDL).
   - **Fix:** Add `CloudFront-Viewer-TLS-Details` to the `/api/*` origin request policy
     and log the group for one session per supported API level, or capture a ClientHello
     from a test device.
   - **Effort:** S. **Blocker:** none.

### P1 (before 2027-03-15 / ≤ 6 months)

2. **Replace the long-lived P-256 device key with a Keystore AES-256-GCM key.**
   - **Where:** `EcdhEs.kt`, `DeviceKeystore.kt`, `keys.ts:65`, `items.ts:306`,
     `crypto-format.md`.
   - **Why:** Long-lived 256-bit ECC is first priority under the ECDLP guidance, and this
     key guards the master key.
   - **Fix:** Add a new `wrapAlg` (AES-256-GCM, IV stored) backed by a hardware Keystore
     AES key with the same user-auth parameters. At next unlock, unwrap via ECDH, re-wrap
     with the AES key and delete the old W# item. This is symmetric, so it is neither
     classical-only ECC nor standalone PQC.
   - **Bonus:** AES Keystore keys with user auth work from API 23, which likely closes the
     "no device route on API 28–30" gap (`DeviceKeystore.kt:42-53`, design open
     question 3).
   - **Effort:** M.
   - **Blocker:** It works only if no future flow wraps to *another* device's public key.
     If cross-device enrolment is wanted, use a **hybrid** KEM instead (ECDH + ML-KEM,
     combined via HKDF, in BC 1.87). That key is software-backed until KeyMint ships
     ML-KEM, which Google lists as future work. Record the choice in `design.md` open
     questions.
3. **Pin the ACM key algorithm and move off RSA-2048** (`cloudfront.tf:17`).
   - **Why:** Today's Chrome-compliance holds only because of a provider default. NSA
     treats RSA-2048 as legacy-only. Chrome says it may tighten leaf key sizes next.
   - **Fix:** Set `key_algorithm = "EC_secp384r1"`. Per AWS, that chains via an ECDSA-384
     intermediate to Amazon Root CA 4 (P-384) (*inferred*; ACM doesn't disclose
     intermediates). After the reissue, re-run the chain check to confirm no P-256 CA.
     Never use `EC_prime256v1`. ACM can't issue RSA-3072/4096; that would take an
     imported certificate.
   - **Effort:** S (`create_before_destroy` is already set).
   - **Blocker:** Very old Android or browser clients without P-384 support, which is
     unlikely at minSdk 28.
4. **Move the viewer TLS policy to TLS 1.3-only** (`cloudfront.tf:225`).
   - **Why:** Removes the classical TLS 1.2 fallback (*live*: ECDHE-X25519 is still
     accepted).
   - **Fix:** Use AWS's TLS 1.3-only security policy (check the exact name in the
     CloudFront docs).
   - **Effort:** S.
   - **Blocker:** Android 9 (API 28 = current `minSdk`) has no platform TLS 1.3. Raise
     `minSdk` (31 is already implied by item 2's open question) or bundle Conscrypt.
5. **Stop sending passwords over the classical Cognito link.**
   - **Why:** Cognito's endpoint is classical-only (*live*), and the app and importer
     send plaintext passwords and refresh tokens to it. NSA PP-26-4956: isolate what
     can't be upgraded.
   - **Fix:** Make passkey (`WEB_AUTHN`) the default and only interactive path in the
     app. In the importer, prefer reusing a refresh token over re-sending the password.
     Remove `PASSWORD` from `allowed_first_auth_factors` (`cognito.tf:45`) once every user
     has a passkey.
   - **Effort:** M.
   - **Blocker:** Cognito always stores a password, and the importer has no WebAuthn. The
     real fix is vendor-side (§4).
6. **Disable the direct `execute-api` endpoint** (`terraform/api.tf:42`,
   `disable_execute_api_endpoint = true`), so every client goes through CloudFront's
   hybrid-capable policy. **Effort:** S. **Blocker:** check that no tool uses the raw
   endpoint.
7. **Stop accepting `RSA-OAEP-256` for new W# writes** (`keys.ts:65`). Keep the decode
   path. **Effort:** S.

### P2 (≤ 2030/2031)

8. **Play signing:** opt into Play's ML-DSA app signing when offered (announced for the
   Android 17 cycle). Prefer a dual or rotation-lineage arrangement over a hard switch.
   Rotate the RSA-2048 upload key. **Effort:** S–M. **Blocker:** Play rollout.
9. **Certificate:** move to a hybrid, dual or ML-DSA certificate when ACM and CloudFront
   offer one. **Blocker:** vendor.
10. **JWT, OIDC and passkey signatures:** these follow Cognito, Google and GitHub.
    Re-check every year. No in-repo fix.
11. **Crypto-format v2 (optional, bundled with other changes):** HKDF/HMAC-SHA-384 for
    CNSA 2.0 alignment. The quantum gain is small with 256-bit keys. **Effort:** L.
12. **Replace the deprecated `security-crypto` 1.1.0** with Keystore AES directly or
    Tink-on-Keystore. **Effort:** M.

### P3 (hygiene)

13. **Keep a CBOM.** This file is it: update it whenever a crypto choice changes, and
    re-run the chain and group checks after every ACM renewal (next leaf expiry
    2027-03-11).
14. **Monitor key-exchange groups in production.** Log the key-exchange group from
    `CloudFront-Viewer-TLS-Details` and alert on classical-only connections and on any
    P-256 CA appearing in the served chain.
15. **Add the missing signatures:** Lambda code signing (AWS Signer), signed release
    tags, and AAB build provenance.
16. **DNSSEC:** if added, note that Route 53 KSKs are ECDSA P-256 (*inferred*), which
    would be a new long-lived 256-bit ECC key.

### Stretch (beyond published guidance, optional)

- **SecP384r1MLKEM1024 on every transport:** not achievable today. CloudFront refuses it
  (*live*; it offers only X25519MLKEM768 and SecP256r1MLKEM768), and Cognito offers no
  hybrid at all. This is a vendor ask.
- **AES-256 bulk cipher in TLS:** CloudFront chose `TLS_AES_128_GCM_SHA256` (*live*).
  Whether the policy can prefer AES-256 is a vendor question.
- **RSA-4096 where RSA is kept:** ACM can't issue it. It would need an imported
  certificate (and lose ACM auto-renewal) or a vendor change. The Play upload key could
  be regenerated as RSA-4096 at the next rotation (S).
- **P-384 + ML-KEM-1024 for the device route:** only relevant if item 2 takes the KEM
  option. Use P-384 rather than P-256 as the classical half.
- **Remove all finite-field DH:** already satisfied (none in use, no DHE offered,
  *live*).

## 4. Third-party and vendor dependencies

| Vendor | Question to ask |
|---|---|
| **AWS Cognito** | When will `cognito-idp` endpoints support hybrid PQ TLS? They are classical-only today (*live*). When will JWTs be ML-DSA-signed or dual-signed? Will Cognito accept ML-DSA WebAuthn credentials? |
| AWS CloudFront | Will it offer SecP384r1MLKEM1024 and a policy that prefers AES-256? Does the origin hop to API Gateway or S3 negotiate a hybrid? When will viewer certificates support hybrid or ML-DSA? |
| AWS ACM / Amazon Trust Services | Which intermediates and roots back `EC_secp384r1` certificates today, and is any P-256 CA (Root CA 3 family) ever served in those chains? What is the plan for the RSA-2048 Starfield G2 cross-sign and Root CA 1? When will RSA-3072+ or ML-DSA public certificates be available? |
| AWS API Gateway | Does the `execute-api` endpoint support hybrid PQ TLS? |
| Google Play | When is the ML-DSA app-signing opt-in, and does it keep a classical signature alongside it? What is the upload-key rotation path? |
| Android / Conscrypt / OkHttp | Is X25519MLKEM768 offered by default on API 31–36? What is the timeline for ML-KEM in KeyMint? |
| Google IdP (optional federation) | Will its public TLS chains be free of P-256 CAs by 2027-03-15? When will ID tokens get a PQ signing algorithm? |
| GitHub (OIDC, Apps) | What is the PQ signing roadmap for OIDC tokens and App JWTs? |
| Passkey providers | Will they support ML-DSA, or composite, credentials? |

The Chrome rule only bites on **browser** paths:

- The instance's web pages (`/privacy`, the discovery doc, a future web client).
- The Cognito hosted UI used for Google federation.

The Android app's OkHttp uses the platform trust store, not Chrome's policy.

## 5. Unknowns and limits

- **Android client TLS:** which group the client actually offers (P0 item 1).
- **Execute-api and origin hops:** PQ status of the `execute-api` endpoint and of
  CloudFront's origin connections.
- **Renewal chain:** the chain after the next ACM renewal (2027-03-11). ACM picks the
  intermediate at random, so the live check above covers one point in time.
- **Not visible from the repo:**
  - The Play app-signing key type.
  - Cognito's JWKS key size.
  - The Google IdP's chain.
- **Web client:** none exists yet, so its WebCrypto implementation was not reviewed.
- **Secrets:** `private/` and the GitHub secrets were not inspected, by design. A human
  must check the keystore, the Play service-account JSON and the App private key, and how
  each is rotated.
- **Python importer:** its dependency versions were not checked for ML-KEM support. They
  don't need it unless P1 item 2 takes the KEM option.
- **The "static public key never leaves the device" mitigation** was confirmed in the
  code but is not a guarantee: a backup, log or attestation export could leak the key.
  Don't rely on it as a control.

## Sources

- [CloudFront supported viewer protocols and ciphers](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/secure-connections-supported-viewer-protocols-ciphers.html)
- [CloudFront TLS policy with post-quantum support (AWS What's New)](https://aws.amazon.com/about-aws/whats-new/2025/09/amazon-cloudfront-TLS-policy-post-quantum-support)
- [CloudFront-Viewer-TLS-Details header write-up](https://dev.classmethod.jp/en/articles/cloudfront-viewer-isp-tls-details/)
- [ACM public certificate characteristics (key algorithms, intermediates, roots)](https://docs.aws.amazon.com/acm/latest/userguide/acm-certificate-characteristics.html)
- [ML-KEM PQ TLS in AWS KMS, ACM, Secrets Manager](https://aws.amazon.com/blogs/security/ml-kem-post-quantum-tls-now-supported-in-aws-kms-acm-and-secrets-manager)
- [AWS: migrating to post-quantum cryptography](https://aws.amazon.com/security/post-quantum-cryptography/migrating-to-post-quantum-cryptography/)
- [Google: PQC in Android (ML-DSA in Keystore, Play signing, KEM roadmap)](https://blog.google/security/security-for-the-quantum-era-implementing-post-quantum-cryptography-in-android/)
- [RFC 10024: PQ/T hybrid key agreement for TLS 1.3](https://www.rfc-editor.org/rfc/rfc10024)
