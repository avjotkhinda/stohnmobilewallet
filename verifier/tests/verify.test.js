import test from "node:test";
import assert from "node:assert/strict";
import { verifyVerdict } from "../src/verify.js";
import { createApp, loadConfig, createNonceStore } from "../src/server.js";

const baseConfig = {
  packageName: "org.stohncoin.wallet",
  acceptedDeviceVerdicts: new Set(["MEETS_DEVICE_INTEGRITY"]),
  allowedVersionCodes: new Set(["100", "101"]),
  requireLicensed: false,
  playProtectRequired: false,
};

function trustedPayload(overrides = {}) {
  return {
    requestDetails: { nonce: "nonce-1", requestPackageName: "org.stohncoin.wallet" },
    appIntegrity: { appRecognitionVerdict: "PLAY_RECOGNIZED", versionCode: 100 },
    deviceIntegrity: { deviceRecognitionVerdict: ["MEETS_DEVICE_INTEGRITY"] },
    ...overrides,
  };
}

test("verifyVerdict returns trusted for a valid payload", () => {
  const r = verifyVerdict(trustedPayload(), { integrityToken: "tok", nonce: "nonce-1" }, baseConfig);
  assert.equal(r.verdict, "trusted");
  assert.equal(r.reason, "ok");
});

test("verifyVerdict rejects nonce mismatch", () => {
  const r = verifyVerdict(trustedPayload(), { integrityToken: "tok", nonce: "other" }, baseConfig);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "nonce_mismatch");
});

test("verifyVerdict rejects package mismatch", () => {
  const p = trustedPayload({ requestDetails: { nonce: "nonce-1", requestPackageName: "com.evil" } });
  const r = verifyVerdict(p, { integrityToken: "tok", nonce: "nonce-1" }, baseConfig);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "package_mismatch");
});

test("verifyVerdict rejects unrecognized app", () => {
  const p = trustedPayload({ appIntegrity: { appRecognitionVerdict: "UNRECOGNIZED_VERSION", versionCode: 100 } });
  const r = verifyVerdict(p, { integrityToken: "tok", nonce: "nonce-1" }, baseConfig);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "app_not_recognized");
});

test("verifyVerdict rejects disallowed version code", () => {
  const p = trustedPayload({ appIntegrity: { appRecognitionVerdict: "PLAY_RECOGNIZED", versionCode: 999 } });
  const r = verifyVerdict(p, { integrityToken: "tok", nonce: "nonce-1" }, baseConfig);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "version_not_allowed");
});

test("verifyVerdict rejects untrusted device", () => {
  const p = trustedPayload({ deviceIntegrity: { deviceRecognitionVerdict: ["MEETS_BASIC_INTEGRITY"] } });
  const r = verifyVerdict(p, { integrityToken: "tok", nonce: "nonce-1" }, baseConfig);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "device_not_trusted");
});

test("verifyVerdict requires license when configured", () => {
  const cfg = { ...baseConfig, requireLicensed: true };
  const r = verifyVerdict(trustedPayload(), { integrityToken: "tok", nonce: "nonce-1" }, cfg);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "not_licensed");
});

test("verifyVerdict rejects missing token", () => {
  const r = verifyVerdict(trustedPayload(), { integrityToken: "", nonce: "nonce-1" }, baseConfig);
  assert.equal(r.verdict, "untrusted");
  assert.equal(r.reason, "missing_integrity_token");
});

test("HTTP endpoint: trusted path returns 200", async () => {
  const mockClient = { decode: async () => trustedPayload() };
  const config = { ...baseConfig };
  const app = createApp({ googleClient: mockClient, config, nonceStore: createNonceStore(300) });
  const server = app.listen(0);
  const port = server.address().port;
  try {
    const res = await fetch(`http://127.0.0.1:${port}/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ integrityToken: "tok", nonce: "nonce-1" }),
    });
    assert.equal(res.status, 200);
    const json = await res.json();
    assert.equal(json.verdict, "trusted");
  } finally {
    server.close();
  }
});

test("HTTP endpoint: replayed nonce returns 403", async () => {
  const mockClient = { decode: async () => trustedPayload() };
  const config = { ...baseConfig };
  const store = createNonceStore(300);
  const app = createApp({ googleClient: mockClient, config, nonceStore: store });
  const server = app.listen(0);
  const port = server.address().port;
  try {
    await fetch(`http://127.0.0.1:${port}/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ integrityToken: "tok", nonce: "nonce-1" }),
    });
    const res2 = await fetch(`http://127.0.0.1:${port}/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ integrityToken: "tok", nonce: "nonce-1" }),
    });
    assert.equal(res2.status, 403);
    const json = await res2.json();
    assert.equal(json.reason, "replayed_nonce");
  } finally {
    server.close();
  }
});

test("HTTP endpoint: malformed request returns 400", async () => {
  const mockClient = { decode: async () => trustedPayload() };
  const config = { ...baseConfig };
  const app = createApp({ googleClient: mockClient, config, nonceStore: createNonceStore(300) });
  const server = app.listen(0);
  const port = server.address().port;
  try {
    const res = await fetch(`http://127.0.0.1:${port}/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ integrityToken: "tok" }),
    });
    assert.equal(res.status, 400);
  } finally {
    server.close();
  }
});

test("HTTP endpoint: google error returns 502", async () => {
  const mockClient = { decode: async () => { throw new Error("boom"); } };
  const config = { ...baseConfig };
  const app = createApp({ googleClient: mockClient, config, nonceStore: createNonceStore(300) });
  const server = app.listen(0);
  const port = server.address().port;
  try {
    const res = await fetch(`http://127.0.0.1:${port}/verify`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ integrityToken: "tok", nonce: "nonce-1" }),
    });
    assert.equal(res.status, 502);
  } finally {
    server.close();
  }
});

test("loadConfig parses env", () => {
  const cfg = loadConfig({
    PLAY_PACKAGE_NAME: "com.example",
    PLAY_INTEGRITY_ACCEPTED_DEVICE_VERDICTS: "MEETS_DEVICE_INTEGRITY,MEETS_BASIC_INTEGRITY",
    PLAY_INTEGRITY_ALLOWED_VERSION_CODES: "1,2",
    PLAY_INTEGRITY_REQUIRE_LICENSED: "true",
  });
  assert.equal(cfg.packageName, "com.example");
  assert.equal(cfg.acceptedDeviceVerdicts.has("MEETS_BASIC_INTEGRITY"), true);
  assert.equal(cfg.allowedVersionCodes.has("2"), true);
  assert.equal(cfg.requireLicensed, true);
});
