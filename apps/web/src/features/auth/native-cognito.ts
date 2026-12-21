import { Amplify } from "aws-amplify";
import { fetchAuthSession, signIn, signOut } from "aws-amplify/auth";
import { cognitoUserPoolsTokenProvider } from "aws-amplify/auth/cognito";
import { sharedInMemoryStorage } from "aws-amplify/utils";
import { clearCognitoChallenge, cognitoPoolId, type CognitoConfig, type CognitoGrant } from "./cognito-flow";

export type NativeLoginResult =
  | Readonly<{ kind: "authenticated"; session: CognitoGrant }>
  | Readonly<{ kind: "verify" | "reset" | "unsupported" }>;

export function createNativeCognito(config: Pick<CognitoConfig, "issuer" | "clientId">) {
  const userPoolId = cognitoPoolId(config.issuer);
  let initialized = false;
  const initialize = () => {
    if (initialized) return;
    Amplify.configure({ Auth: { Cognito: {
      userPoolId, userPoolClientId: config.clientId, loginWith: { email: true },
    } } });
    // Amplify.configure resets the singleton storage; override it before any SDK authentication.
    cognitoUserPoolsTokenProvider.setKeyValueStorage(sharedInMemoryStorage);
    initialized = true;
  };
  return {
    async signIn(email: string, password: string): Promise<NativeLoginResult> {
      initialize();
      try {
        const result = await signIn({ username: email, password, options: { authFlowType: "USER_SRP_AUTH" } });
        const step = result.nextStep.signInStep;
        if (step === "CONFIRM_SIGN_UP") return { kind: "verify" };
        if (step === "RESET_PASSWORD") return { kind: "reset" };
        if (!result.isSignedIn || step !== "DONE") return { kind: "unsupported" };
        const access = (await fetchAuthSession()).tokens?.accessToken;
        const payload = access?.payload;
        const exp = payload?.exp;
        if (!access || payload?.iss !== config.issuer || payload.client_id !== config.clientId
          || payload.token_use !== "access" || typeof payload.sub !== "string" || !payload.sub
          || typeof exp !== "number" || !Number.isSafeInteger(exp * 1000) || exp * 1000 <= Date.now()) {
          throw new Error("Invalid Cognito access session");
        }
        return { kind: "authenticated", session: { accessToken: access.toString(), expiresAt: exp * 1000 } };
      } finally {
        clearCognitoChallenge(window.sessionStorage);
      }
    },
    async clear() {
      if (!initialized) return;
      try { await signOut(); }
      finally {
        await sharedInMemoryStorage.clear();
        clearCognitoChallenge(window.sessionStorage);
      }
    },
  };
}
