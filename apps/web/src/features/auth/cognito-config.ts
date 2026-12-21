export type CognitoConfig = Readonly<{ issuer: string; clientId: string }>;
export type CognitoGrant = Readonly<{ accessToken: string; expiresAt: number }>;

export function cognitoPoolId(issuer: string): string {
  const match = /^https:\/\/cognito-idp\.([a-z0-9-]+)\.amazonaws\.com\/(\1_[A-Za-z0-9]+)$/.exec(issuer);
  if (!match?.[2]) throw new Error("Invalid Cognito user pool issuer");
  return match[2];
}

export function validateCognitoConfig(config: CognitoConfig): CognitoConfig {
  cognitoPoolId(config.issuer);
  if (!config.clientId || config.clientId.length > 128 || /[^a-zA-Z0-9]/.test(config.clientId)) throw new Error("Invalid Cognito client");
  return config;
}

export function clearCognitoChallenge(storage: Pick<Storage, "removeItem">) {
  // Amplify Auth 6.x persists multi-step challenges independently of the token provider.
  for (const suffix of ["username", "challengeName", "signInSession", "expiry"]) {
    storage.removeItem("CognitoSignInState." + suffix);
  }
  storage.removeItem("bidflow.cognito.pending");
}
