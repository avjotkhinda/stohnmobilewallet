// Pure verification logic for a decoded Play Integrity payload.
// No network, no storage. Returns { verdict, reason, deviceVerdict }.

export function verifyVerdict(decodedPayload, request, config) {
  const payload = decodedPayload || {};
  const rd = payload.requestDetails || {};
  const ai = payload.appIntegrity || {};
  const di = payload.deviceIntegrity || {};
  const ad = payload.accountDetails || {};
  const ed = payload.environmentDetails || {};

  if (!request || typeof request.integrityToken !== "string" || !request.integrityToken) {
    return { verdict: "untrusted", reason: "missing_integrity_token", deviceVerdict: [] };
  }
  if (typeof request.nonce !== "string" || !request.nonce) {
    return { verdict: "untrusted", reason: "missing_nonce", deviceVerdict: [] };
  }

  if (rd.nonce !== request.nonce) {
    return { verdict: "untrusted", reason: "nonce_mismatch", deviceVerdict: [] };
  }
  if (rd.requestPackageName !== config.packageName) {
    return { verdict: "untrusted", reason: "package_mismatch", deviceVerdict: [] };
  }
  if (ai.appRecognitionVerdict !== "PLAY_RECOGNIZED") {
    return { verdict: "untrusted", reason: "app_not_recognized", deviceVerdict: [] };
  }
  if (config.allowedVersionCodes.size > 0) {
    if (!config.allowedVersionCodes.has(String(ai.versionCode))) {
      return { verdict: "untrusted", reason: "version_not_allowed", deviceVerdict: [] };
    }
  }
  const deviceVerdicts = Array.isArray(di.deviceRecognitionVerdict)
    ? di.deviceRecognitionVerdict
    : [];
  const accepted = deviceVerdicts.filter((v) => config.acceptedDeviceVerdicts.has(v));
  if (accepted.length === 0) {
    return { verdict: "untrusted", reason: "device_not_trusted", deviceVerdict: deviceVerdicts };
  }
  if (config.requireLicensed && ad.appLicensingVerdict !== "LICENSED") {
    return { verdict: "untrusted", reason: "not_licensed", deviceVerdict: deviceVerdicts };
  }
  if (config.playProtectRequired) {
    const pp = ed.playProtectVerdict;
    if (pp !== "NO_ISSUES" && pp !== "NO_DATA") {
      return { verdict: "untrusted", reason: "play_protect_issue", deviceVerdict: deviceVerdicts };
    }
  }
  return { verdict: "trusted", reason: "ok", deviceVerdict: deviceVerdicts };
}
