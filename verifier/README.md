# Stohn Play Integrity verifier

Backend service that verifies Google Play Integrity tokens. The Android app
client is deferred; this service is implemented first.

## Run locally

```sh
cd verifier
npm install
cp .env.example .env
# edit .env to point at a real service account key
npm start
```

## Test

```sh
cd verifier
npm test
```

## Endpoints

- `GET /health` -> `{ "ok": true }`
- `POST /verify` with `{ "integrityToken", "nonce" }`.

## Configuration

See `.env.example`. The service account must have access to the Play Integrity
API in the Google Cloud project linked to the app in Google Play Console.

## Deployment

Not deployed yet. Deploy only after a Google Cloud project, service account, and
hosting platform are available. Do not commit service account keys.