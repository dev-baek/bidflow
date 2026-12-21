import { useMemo } from "react";
import { RouterProvider } from "react-router-dom";
import type { RuntimeConfig, RuntimeConfigResult } from "../shared/config/runtime-config";
import { createAppRouter } from "./create-router";
import { AuthProvider, type CognitoBrowser } from "../features/auth/auth-context";
import { clearCognitoChallenge, validateCognitoConfig } from "../features/auth/cognito-config";
import { ConfigErrorPage } from "./ConfigErrorPage";

export type AppProps = Readonly<{
  configResult: RuntimeConfigResult;
}>;

export function App({ configResult }: AppProps) {
  return configResult.ok ? <ConfiguredApp config={configResult.value} /> : <ConfigErrorPage reason={configResult.reason} />;
}

function ConfiguredApp({ config }: Readonly<{ config: RuntimeConfig }>) {
  const { apiBaseUrl, wsBaseUrl } = config;
  const cognito = useMemo<CognitoBrowser | null>(() => {
    if (!config.cognito) return null;
    const settings = config.cognito;
    try {
      if (!window.crypto.subtle || !(window.location.protocol === "https:"
        || (window.location.protocol === "http:" && window.location.hostname === "localhost"))) return null;
      validateCognitoConfig(settings);
      clearCognitoChallenge(window.sessionStorage);
      let native: Promise<CognitoBrowser["native"]> | undefined;
      const load = () => native ??= import("../features/auth/native-cognito").then(module => module.createNativeCognito(settings))
        .catch(error => { native = undefined; throw error; });
      return {
        native: {
          async signIn(email, password) { return (await load()).signIn(email, password); },
          async account(action) { return (await load()).account(action); },
          async clear() { if (native) await (await native).clear(); },
        },
      };
    } catch { return null; }
  }, [config.cognito]);
  const invalidAuth = cognito === null;
  const router = useMemo(() => invalidAuth ? null : createAppRouter(apiBaseUrl, wsBaseUrl),
    [apiBaseUrl, wsBaseUrl, invalidAuth]);
  if (!router || cognito === null) return <ConfigErrorPage reason="cognito" />;

  return (
    <AuthProvider cognito={cognito}>
      <RouterProvider router={router} />
    </AuthProvider>
  );
}
