import { defineConfig } from "@playwright/test";

const baseURL = "http://localhost:4176";

export default defineConfig({
  testDir: "./e2e-ui",
  workers: 1,
  outputDir: "test-results-ui",
  reporter: [["list"], ["html", { outputFolder: "playwright-report-ui", open: "never" }]],
  use: { baseURL, screenshot: "only-on-failure", trace: "retain-on-failure", serviceWorkers: "block" },
  webServer: {
    command: "npm exec -- vite --host localhost --port 4176 --strictPort",
    url: baseURL,
    reuseExistingServer: false,
    env: {
      VITE_AUTH_MODE: "cognito",
      VITE_API_BASE_URL: "https://api.fixture.test",
      VITE_WS_BASE_URL: "wss://api.fixture.test",
      VITE_COGNITO_ISSUER: "https://cognito-idp.ap-northeast-1.amazonaws.com/ap-northeast-1_fixture",
      VITE_COGNITO_ORIGIN: "https://login.fixture.test",
      VITE_COGNITO_CLIENT_ID: "fixtureclient",
      VITE_COGNITO_REDIRECT_URI: `${baseURL}/auth/callback`,
    },
  },
});
