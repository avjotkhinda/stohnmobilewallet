import { GoogleAuth } from "google-auth-library";

const SCOPE = "https://www.googleapis.com/auth/playintegrity";

export function createGoogleClient(config) {
  const auth = new GoogleAuth({
    keyFile: config.keyFile || undefined,
    credentials: config.credentials || undefined,
    scopes: [SCOPE],
  });

  async function getAccessToken() {
    const client = await auth.getClient();
    const tokenResponse = await client.getAccessToken();
    const token = typeof tokenResponse === "string" ? tokenResponse : tokenResponse?.token;
    if (!token) throw new Error("failed to obtain access token");
    return token;
  }

  async function decode(packageName, integrityToken) {
    const accessToken = await getAccessToken();
    const url = `https://playintegrity.googleapis.com/v1/${encodeURIComponent(packageName)}:decodeIntegrityToken`;
    const res = await fetch(url, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${accessToken}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ integrityToken }),
    });
    const text = await res.text();
    let json;
    try {
      json = text ? JSON.parse(text) : {};
    } catch {
      throw new Error("invalid JSON from Google API");
    }
    if (!res.ok) {
      const msg = json?.error?.message || `google api status ${res.status}`;
      throw new Error(msg);
    }
    return json;
  }

  return { decode };
}
