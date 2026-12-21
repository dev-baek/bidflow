import { defineConfig } from "@playwright/test";
import { issuer } from "./e2e-fixtures/native-cognito";

const baseURL = "http://localhost:15700";

export default defineConfig({
  testDir: "./e2e",
  testMatch: "marketplace-activity.spec.ts",
  timeout: 90_000,
  workers: 1,
  retries: 0,
  use: { baseURL, ignoreHTTPSErrors: true, serviceWorkers: "block" },
  webServer: {
    command: "npm exec -- vite build --outDir dist/activity-e2e && npm exec -- vite preview --outDir dist/activity-e2e --host localhost --port 15700 --strictPort",
    url: baseURL,
    reuseExistingServer: false,
    env: {
      VITE_AUTH_MODE: "cognito",
      VITE_API_BASE_URL: "https://localhost:18443",
      VITE_WS_BASE_URL: "wss://localhost:18443",
      VITE_COGNITO_ISSUER: issuer,
      VITE_COGNITO_CLIENT_ID: "browserTest",
    },
  },
});
