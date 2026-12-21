import { Amplify } from "aws-amplify";
import { fetchAuthSession, signIn, signOut, signUp, confirmSignUp, resendSignUpCode, resetPassword, confirmResetPassword } from "aws-amplify/auth";
import { cognitoUserPoolsTokenProvider } from "aws-amplify/auth/cognito";
import { sharedInMemoryStorage } from "aws-amplify/utils";
import { clearCognitoChallenge, validateCognitoConfig, cognitoPoolId, type CognitoConfig, type CognitoGrant } from "./cognito-config";
import { accountError, signupResult, resetResult, type AccountAction, type AccountResult } from "./account-flow";

export type NativeLoginResult =
  | Readonly<{ kind: "authenticated"; session: CognitoGrant }>
  | Readonly<{ kind: "verify" | "reset" | "unsupported" }>;

export function createNativeCognito(config: CognitoConfig) {
  validateCognitoConfig(config);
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
    async account(action: AccountAction): Promise<AccountResult> {
      initialize();
      const username = action.email;
      try {
        switch (action.kind) {
          case "signup": {
            const result = await signUp({ username, password: action.password, options: { userAttributes: { email: username } } });
            return signupResult(result.isSignUpComplete, result.nextStep.signUpStep);
          }
          case "verify": {
            const result = await confirmSignUp({ username, confirmationCode: action.code });
            return signupResult(result.isSignUpComplete, result.nextStep.signUpStep);
          }
          case "resend":
            await resendSignUpCode({ username });
            return { kind: "code-sent" };
          case "request-reset": {
            const result = await resetPassword({ username });
            return resetResult(result.nextStep.resetPasswordStep);
          }
          case "confirm-reset":
            await confirmResetPassword({ username, confirmationCode: action.code, newPassword: action.password });
            return { kind: "complete" };
        }
      } catch (error) { return accountError(action.kind, error); }
      finally { clearCognitoChallenge(window.sessionStorage); }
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
