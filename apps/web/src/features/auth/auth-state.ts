import type { CognitoGrant } from "./cognito-config";

export type AuthState =
  | Readonly<{ mode: "ANONYMOUS" }>
  | Readonly<{ mode: "AUTHENTICATING"; provider: "COGNITO" }>
  | Readonly<{ mode: "AUTHENTICATED"; session: CognitoGrant; provider: "COGNITO" }>
  | Readonly<{ mode: "FAILED"; message: string; recovery?: "verify" | "reset" }>
  | Readonly<{ mode: "EXPIRED" }>;

export type AuthAction =
  | Readonly<{ type: "COGNITO_SIGN_IN_REQUESTED" }>
  | Readonly<{ type: "COGNITO_AUTHENTICATED"; session: CognitoGrant }>
  | Readonly<{ type: "AUTHENTICATION_FAILED"; message: string; recovery?: "verify" | "reset" }>
  | Readonly<{ type: "SESSION_EXPIRED" }>
  | Readonly<{ type: "SIGNED_OUT" }>;

export function createAuthState(): AuthState {
  return { mode: "ANONYMOUS" };
}

export function authReducer(state: AuthState, action: AuthAction): AuthState {
  switch (action.type) {
    case "COGNITO_SIGN_IN_REQUESTED":
      return { mode: "AUTHENTICATING", provider: "COGNITO" };
    case "COGNITO_AUTHENTICATED":
      return state.mode === "AUTHENTICATING" && state.provider === "COGNITO"
        ? { mode: "AUTHENTICATED", session: action.session, provider: "COGNITO" }
        : state;
    case "AUTHENTICATION_FAILED":
      return { mode: "FAILED", message: action.message, ...(action.recovery ? { recovery: action.recovery } : {}) };
    case "SESSION_EXPIRED":
      return { mode: "EXPIRED" };
    case "SIGNED_OUT":
      return createAuthState();
  }
}
