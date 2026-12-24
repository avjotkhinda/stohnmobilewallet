import express from "express";
import { verifyVerdict } from "./verify.js";

export function loadConfig(env = process.env) {
  const accepted = (env.PLAY_INTEGRITY_ACCEPTED_DEVICE_VERDICTS || "MEETS_DEVICE_INTEGRITY")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);
  const allowedVersions = (env.PLAY_INTEGRITY_ALLOWED_VERSION_CODES || "")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);
  return {
    packageName: env.PLAY_PACKAGE_NAME || "org.stohncoin.wallet",
    acceptedDeviceVerdicts: new Set(accepted),
    allowedVersionCodes: new Set(allowedVersions),
    requireLicensed: env.PLAY_INTEGRITY_REQUIRE_LICENSED === "true",
    playProtectRequired: env.PLAY_INTEGRITY_PLAY_PROTECT_REQUIRED === "true",
    nonceTtlSeconds: Number(env.PLAY_INTEGRITY_NONCE_TTL_SECONDS || 300),
    keyFile: env.GOOGLE_APPLICATION_CREDENTIALS || "",
    credentials: env.GOOGLE_SERVICE_ACCOUNT_JSON
      ? safeParseJson(env.GOOGLE_SERVICE_ACCOUNT_JSON)
      : undefined,
  };
}

function safeParseJson(s) {
  try {
    return JSON.parse(s);
  } catch {
    return undefined;
  }
}

export function createNonceStore(ttlSeconds) {
  const seen = new Map();
  return {
    isReplay(nonce) {
      const now = Date.now();
      const ts = seen.get(nonce);
      if (ts !== undefined && now - ts < ttlSeconds * 1000) return true;
      return false;
    },
    record(nonce) {
      seen.set(nonce, Date.now());
      // prune
      const cutoff = Date.now() - ttlSeconds * 1000;
      for (const [k, v] of seen) {
        if (v < cutoff) seen.delete(k);
      }
    },
  };
}

export function createApp({ googleClient, config, nonceStore } = {}) {
  const app = express();
  app.use(express.json({ limit: "64kb" }));

  app.get("/health", (_req, res) => {
    res.json({ ok: true });
  });

  app.post("/verify", async (req, res) => {
    const body = req.body || {};
    const integrityToken = body.integrityToken;
    const nonce = body.nonce;

    if (typeof integrityToken !== "string" || !integrityToken) {
      return res.status(400).json({ verdict: "untrusted", reason: "missing_integrity_token" });
    }
    if (typeof nonce !== "string" || !nonce) {
      return res.status(400).json({ verdict: "untrusted", reason: "missing_nonce" });
    }

    if (nonceStore && nonceStore.isReplay(nonce)) {
      return res.status(403).json({ verdict: "untrusted", reason: "replayed_nonce" });
    }

    let decoded;
    try {
      decoded = await googleClient.decode(config.packageName, integrityToken);
    } catch (err) {
      return res.status(502).json({ verdict: "untrusted", reason: "google_api_error", detail: String(err?.message || err) });
    }

    const result = verifyVerdict(decoded, { integrityToken, nonce }, config);
    if (result.verdict === "trusted" && nonceStore) {
      nonceStore.record(nonce);
    }
    const status = result.verdict === "trusted" ? 200 : 403;
    return res.status(status).json(result);
  });

  return app;
}

// Start when run directly.
if (import.meta.url === `file://${process.argv[1]}`) {
  const config = loadConfig();
  const { createGoogleClient } = await import("./googleClient.js");
  let googleClient;
  try {
    googleClient = createGoogleClient(config);
  } catch (err) {
    console.error("failed to create google client:", err?.message || err);
    process.exit(1);
  }
  const nonceStore = createNonceStore(config.nonceTtlSeconds);
  const app = createApp({ googleClient, config, nonceStore });
  const port = Number(process.env.PORT || 8080);
  const keyPath = process.env.TLS_KEY_PATH;
  const certPath = process.env.TLS_CERT_PATH;
  if (keyPath && certPath) {
    const { readFileSync } = await import("node:fs");
    const https = await import("node:https");
    const server = https.createServer(
      { key: readFileSync(keyPath), cert: readFileSync(certPath) },
      app
    );
    server.listen(port, () => {
      console.log(`play-integrity-verifier listening on https://0.0.0.0:${port}`);
    });
  } else {
    console.warn("TLS_KEY_PATH/TLS_CERT_PATH not set: listening over HTTP (dev only)");
    app.listen(port, () => {
      console.log(`play-integrity-verifier listening on http://0.0.0.0:${port}`);
    });
  }
}
