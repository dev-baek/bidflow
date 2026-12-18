import type { AccessTokenSource } from "../../shared/api/api-client";

// Synthetic Cognito subjects for isolated browser/unit fixtures, not a runtime login path.
const members = new Map<string, string>();
const accesses = new Map<string, AccessTokenSource>();
export const fixtureIssuer = "https://issuer.example.test/pool";
export function fixtureSubject(name: string) {
  if (!members.has(name)) members.set(name, "10000000-0000-4000-8000-" + String(members.size + 1).padStart(12, "0"));
  return members.get(name)!;
}
export function fixtureAccess(name: string): AccessTokenSource {
  const existing = accesses.get(name);
  if (existing) return existing;
  const token = "header." + btoa(JSON.stringify({ sub: fixtureSubject(name), iss: fixtureIssuer }))
    .replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "") + ".fixture";
  const access = { token: () => token, unauthorized: () => {} };
  accesses.set(name, access);
  return access;
}
