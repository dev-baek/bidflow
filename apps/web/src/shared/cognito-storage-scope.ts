const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export const isUuid = (id: unknown): id is string => typeof id === "string" && uuid.test(id);

// Unverified claims only partition browser storage; the API verifies the bearer and receipt owner.
export function cognitoReceiptScope(token: string | undefined) {
  if (!token || token.length > 16_384) return undefined;
  const parts = token.split(".");
  if (parts.length !== 3 || parts.some(part => !part || /[^A-Za-z0-9_-]/.test(part))) return undefined;
  try {
    const claims = JSON.parse(atob(parts[1]!.replaceAll("-", "+").replaceAll("_", "/")));
    if (!isUuid(claims?.sub) || typeof claims?.iss !== "string" || claims.iss.length > 2_048) return undefined;
    const issuer = new URL(claims.iss);
    return issuer.protocol === "https:" && !issuer.username && !issuer.password && !issuer.search && !issuer.hash
      ? { seller: claims.sub, issuer: issuer.href } : undefined;
  } catch { return undefined; }
}
