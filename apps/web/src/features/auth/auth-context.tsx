import { createContext, useCallback, useContext, useEffect, useMemo, useReducer, useRef, useState, type ReactNode } from "react";
import type { AccessTokenSource } from "../../shared/api/api-client";
import { authReducer, createAuthState, type AuthState } from "./auth-state";
import type { createNativeCognito } from "./native-cognito";
import { accountError, type AccountAction, type AccountHint, type AccountResult } from "./account-flow";

export type CognitoBrowser = Readonly<{
  native: ReturnType<typeof createNativeCognito>;
}>;

type AuthContextValue = Readonly<{
  state: AuthState;
  cognitoAccess?: AccessTokenSource & { id: number };
  nativeBusy: boolean;
  signInNative(email: string, password: string): Promise<void>;
  accountHint?: AccountHint;
  rememberAccount(hint?: AccountHint): void;
  requestAccount(action: AccountAction): Promise<AccountResult>;
  signOut(): void;
  expire(): void;
}>;

const AuthContext = createContext<AuthContextValue | undefined>(undefined);

export function AuthProvider({ children, cognito }: Readonly<{ children: ReactNode; cognito: CognitoBrowser }>) {
  const [state, dispatch] = useReducer(authReducer, undefined, createAuthState);
  const generation = useRef(0);
  const authenticated = useRef(false);
  const busy = useRef(false);
  const [nativeBusy, setNativeBusy] = useState(false);
  const [accountHint, rememberAccount] = useState<AccountHint>();
  const lockNative = useCallback((locked: boolean) => {
    busy.current = locked;
    setNativeBusy(locked);
  }, []);
  const clearNative = useCallback(async () => {
    try { await cognito.native.clear(); } catch { /* Local session was already invalidated. */ }
  }, [cognito]);
  const reset = useCallback((type: "SIGNED_OUT" | "SESSION_EXPIRED") => {
    const wasAuthenticated = authenticated.current;
    authenticated.current = false;
    generation.current++;
    rememberAccount(undefined);
    dispatch({ type });
    if (wasAuthenticated && !busy.current) {
      lockNative(true);
      void clearNative().finally(() => lockNative(false));
    }
  }, [clearNative, lockNative]);
  const fail = (attempt: number) => {
    if (attempt === generation.current) dispatch({ type: "AUTHENTICATION_FAILED", message: "로그인에 실패했습니다. 다시 시도하세요." });
  };
  const session = state.mode === "AUTHENTICATED" && state.provider === "COGNITO" ? state.session : undefined;
  const cognitoAccess = useMemo(() => {
    if (!session) return undefined;
    const id = generation.current;
    return {
      id,
      token: () => id === generation.current && Date.now() < session.expiresAt ? session.accessToken : undefined,
      unauthorized: () => { if (id === generation.current) reset("SESSION_EXPIRED"); },
    };
  }, [session, reset]);
  useEffect(() => {
    if (!session) return;
    const attempt = generation.current;
    let timer: ReturnType<typeof setTimeout>;
    const check = () => {
      if (attempt !== generation.current) return;
      const remaining = session.expiresAt - Date.now();
      if (remaining <= 0) reset("SESSION_EXPIRED");
      else timer = setTimeout(check, Math.min(remaining, 2_147_483_647));
    };
    check();
    return () => clearTimeout(timer);
  }, [session, reset]);
  const value: AuthContextValue = {
    state,
    cognitoAccess,
    nativeBusy,
    accountHint,
    rememberAccount,
    async signInNative(email, password) {
      if (busy.current || authenticated.current) return;
      lockNative(true);
      const attempt = ++generation.current;
      dispatch({ type: "COGNITO_SIGN_IN_REQUESTED" });
      try {
        const result = await cognito.native.signIn(email, password);
        if (attempt !== generation.current) return;
        if (result.kind === "authenticated") {
          if (result.session.expiresAt <= Date.now()) return reset("SESSION_EXPIRED");
          authenticated.current = true;
          rememberAccount(undefined);
          dispatch({ type: "COGNITO_AUTHENTICATED", session: result.session });
        } else {
          const message = {
            verify: "이메일 인증을 완료한 뒤 로그인하세요.",
            reset: "비밀번호 재설정이 필요합니다. 아래에서 재설정하세요.",
            unsupported: "지원하지 않는 인증 단계입니다. 서비스 운영자에게 문의하세요.",
          }[result.kind];
          dispatch({ type: "AUTHENTICATION_FAILED", message,
            ...(result.kind === "unsupported" ? {} : { recovery: result.kind }) });
        }
      } catch { fail(attempt); }
      finally {
        if (attempt !== generation.current || !authenticated.current) await clearNative();
        lockNative(false);
      }
    },
    async requestAccount(action) {
      if (busy.current || authenticated.current) return { kind: "error", message: "다른 인증 요청을 처리하고 있습니다." };
      lockNative(true);
      const attempt = ++generation.current;
      dispatch({ type: "SIGNED_OUT" });
      try {
        const result = await cognito.native.account(action);
        return attempt === generation.current ? result : { kind: "error", message: "인증 요청이 취소되었습니다." };
      } catch (error) { return accountError(action.kind, error); }
      finally { lockNative(false); }
    },
    signOut() {
      reset("SIGNED_OUT");
    },
    expire() {
      reset("SESSION_EXPIRED");
    },
  };

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const value = useContext(AuthContext);
  if (!value) {
    throw new Error("useAuth must be used inside AuthProvider");
  }
  return value;
}
