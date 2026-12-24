# Play Integrity verifier (design, not deployed)

This document designs the backend verification service for the optional Play
Integrity flow. Nothing here is deployed. The app-side client is deferred and
will be re-added together with this verifier. See `SECURITY.md` for the app's
current position: no local rooted-device detection, secrets protected by
Android Keystore and biometrics.

## Purpose

The app can fetch a Play Integrity token and send it to a backend. The backend
calls Google's Play Integrity API to decode the token, checks the verdict, and
returns a result. The app does not trust the client-side token on its own; the
verifier is the only authority. The app keeps working if the verifier is
unreachable.

## Endpoint

- Method and path: `POST /verify`
- Transport: HTTPS only. Plain HTTP must be refused.
- Request body (JSON):

```json
{ "integrityToken": "<token from the app>", "nonce": "<nonce the app generated>" }
```

- Response (JSON):

```json
{ "verdict": "trusted" | "untrusted", "reason": "<machine-readable code>", "deviceVerdict": ["MEETS_DEVICE_INTEGRITY"] }
```

- Status codes:
  - `200` with `verdict: "trusted"` when every check passes.
  - `403` with `verdict: "untrusted"` when a check fails.
  - `400` when the request is malformed.
  - `502` when Google's API cannot be reached or returns an error.

The client must treat any non-`200` as "not trusted" and must not block the
app on the result.

## Checks (in order)

1. Validate the request: `integrityToken` and `nonce` present and non-empty.
2. Call Google `playintegrity.googleapis.com/v1/{packageName}:decodeIntegrityToken`
   with body `{ "integrityToken": "<token>" }`, using a service account access
   token with scope `https://www.googleapis.com/auth/playintegrity`.
3. Compare `tokenPayloadExternal.requestDetails.nonce` to the request `nonce`.
   Mismatch means replay or tampering: reject.
4. Compare `requestDetails.requestPackageName` to the configured package name
   (`org.stohncoin.wallet`).
5. Check `appIntegrity.appRecognitionVerdict` equals `PLAY_RECOGNIZED`.
6. Check `appIntegrity.versionCode` is in the configured allow-list of
   released version codes.
7. Check `deviceIntegrity.deviceRecognitionVerdict` contains at least one
   accepted verdict (for example `MEETS_DEVICE_INTEGRITY`; optionally
   `MEETS_STRONG_INTEGRITY` or `MEETS_BASIC_INTEGRITY`).
8. Optionally check `accountDetails.appLicensingVerdict` (for example
   `LICENSED`) if licensing matters for the build.
9. Optionally check `environmentDetails` (Play Protect verdict, app access
   risk) when those signals are needed.

Reject the request if any check fails. Check `requestDetails` first, before
trusting any other field.

## Replay protection

The app generates a fresh random nonce for each request. The verifier compares
the nonce in the decoded token to the nonce in the request. To also stop a
captured `{token, nonce}` pair from being replayed, the verifier should keep
seen nonces in a short-lived store (for example 5 minutes) and reject
duplicates.

## Required Google credentials

- A Google Cloud project linked to the app in Google Play Console.
- The Play Integrity API enabled in that project.
- A service account created in that project.
- The service account granted access to the app in Play Console (at least
  "View app information"; Play Console may require a higher role for Integrity
  API access).
- A JSON key for the service account, stored in a secret manager. Never commit
  it.
- OAuth scope: `https://www.googleapis.com/auth/playintegrity`.

## Configuration (environment variables)

- `GOOGLE_APPLICATION_CREDENTIALS`: path to the service account JSON key, or
  the JSON content injected by the secret manager.
- `PLAY_PACKAGE_NAME`: `org.stohncoin.wallet`.
- `PLAY_INTEGRITY_ACCEPTED_DEVICE_VERDICTS`: comma-separated list, for example
  `MEETS_DEVICE_INTEGRITY`.
- `PLAY_INTEGRITY_ALLOWED_VERSION_CODES`: comma-separated list of released
  version codes.
- `PLAY_INTEGRITY_NONCE_TTL_SECONDS`: replay window, for example `300`.
- `VERIFIER_PORT` and TLS certificate paths.

## Setup steps (no deployment)

1. In Google Play Console, link the app to a Google Cloud project (Setup, then
   API access, or the Play Integrity setup page).
2. Enable the Play Integrity API in that project.
3. Create a service account in Google Cloud IAM.
4. In Play Console, grant that service account access to the app with at least
   "View app information".
5. Create and download a JSON key for the service account; store it in a secret
   manager.
6. Implement the `/verify` endpoint using a Google API client library
   (for example `google-api-python-client` with `google-auth`).
7. Configure the environment variables above and TLS.
8. Test with the Play Integrity demo app and sample tokens before wiring the
   app client.

## Implementation

A working implementation lives in `verifier/` (Node.js, Express). It contains
`src/verify.js` (pure checks), `src/googleClient.js` (Google API call),
`src/server.js` (HTTP endpoint and replay store), tests in `tests/`, and
`.env.example`. Run with `cd verifier && npm install && npm test`.

## Reference implementation (sketch)

```python
from fastapi import FastAPI, HTTPException
from pydantic import BaseModel
import os, time
from google.oauth2 import service_account
from googleapiclient.discovery import build

app = FastAPI()
creds = service_account.Credentials.from_service_account_file(
    os.environ["GOOGLE_APPLICATION_CREDENTIALS"],
    scopes=["https://www.googleapis.com/auth/playintegrity"],
)
service = build("playintegrity", "v1", credentials=creds)
PACKAGE = os.environ["PLAY_PACKAGE_NAME"]
ACCEPTED = set(os.environ["PLAY_INTEGRITY_ACCEPTED_DEVICE_VERDICTS"].split(","))
ALLOWED_VERSIONS = set(os.environ["PLAY_INTEGRITY_ALLOWED_VERSION_CODES"].split(","))
seen_nonces = {}

class Request(BaseModel):
    integrityToken: str
    nonce: str

@app.post("/verify")
def verify(req: Request):
    if not req.integrityToken or not req.nonce:
        raise HTTPException(status_code=400, detail="missing fields")
    # replay check
    now = time.time()
    if req.nonce in seen_nonces and now - seen_nonces[req.nonce] < int(os.environ.get("PLAY_INTEGRITY_NONCE_TTL_SECONDS", "300")):
        return {"verdict": "untrusted", "reason": "replayed_nonce"}
    try:
        resp = service.v1().decodeIntegrityToken(
            packageName=PACKAGE, body={"integrityToken": req.integrityToken}
        ).execute()
    except Exception:
        raise HTTPException(status_code=502, detail="google api error")
    payload = resp.get("tokenPayloadExternal", {})
    rd = payload.get("requestDetails", {})
    if rd.get("nonce") != req.nonce:
        return {"verdict": "untrusted", "reason": "nonce_mismatch"}
    if rd.get("requestPackageName") != PACKAGE:
        return {"verdict": "untrusted", "reason": "package_mismatch"}
    ai = payload.get("appIntegrity", {})
    if ai.get("appRecognitionVerdict") != "PLAY_RECOGNIZED":
        return {"verdict": "untrusted", "reason": "app_not_recognized"}
    if str(ai.get("versionCode")) not in ALLOWED_VERSIONS:
        return {"verdict": "untrusted", "reason": "version_not_allowed"}
    di = payload.get("deviceIntegrity", {})
    verdicts = set(di.get("deviceRecognitionVerdict", []))
    if not (verdicts & ACCEPTED):
        return {"verdict": "untrusted", "reason": "device_not_trusted", "deviceVerdict": list(verdicts)}
    seen_nonces[req.nonce] = now
    return {"verdict": "trusted", "deviceVerdict": list(verdicts)}
```

## App-side re-integration (when ready)

When the verifier is live, re-add the client and verifier together:

1. Re-add the `com.google.android.play:integrity` dependency and the
   `PlayIntegrityClient` class (fetch token, POST to the HTTPS endpoint).
2. Re-add the `PLAY_INTEGRITY_VERIFICATION_URL` BuildConfig field and the
   `-Pstohn.playIntegrityVerificationUrl` / `STOHN_PLAY_INTEGRITY_VERIFICATION_URL`
   inputs.
3. Set the endpoint to the verifier's HTTPS URL.
4. Add tests for nonce generation and HTTPS-only posting.
5. Update `SECURITY.md` to describe the live flow.

Until then, Play Integrity stays deferred and the app relies on Android
Keystore and biometric authentication.