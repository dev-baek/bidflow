import { expect, type Page } from "@playwright/test";

// Nonexistent pool; every request to the regional endpoint is intercepted in tests.
export const issuer = "https://cognito-idp.ap-northeast-1.amazonaws.com/ap-northeast-1_fixture";
const endpoint = new URL(issuer).origin;
const encode = (value: object) => Buffer.from(JSON.stringify(value)).toString("base64url");
const jwt = (payload: object) => encode({ alg: "RS256", kid: "fixture" }) + "." + encode(payload) + ".fixture";
const username = "member@example.test";
const subject = "10000000-0000-4000-8000-000000000001";

export function nativeTokens(clientId: string, accountSubject = subject) {
  const iat = Math.floor(Date.now() / 1000);
  const common = { iss: issuer, sub: accountSubject, iat, exp: iat + 3600 };
  return {
    AccessToken: jwt({ ...common, client_id: clientId, token_use: "access", username }),
    IdToken: jwt({ ...common, aud: clientId, token_use: "id", "cognito:username": username }),
    RefreshToken: "synthetic-refresh-token", ExpiresIn: 3600, TokenType: "Bearer",
  };
}

export async function mockNativeCognito(page: Page, clientId: string, tokens: ReturnType<typeof nativeTokens>, challenge = false) {
  const requests: string[] = [];
  await page.route(endpoint + "/**", async route => {
    const request = route.request();
    const headers = { "access-control-allow-origin": "*", "access-control-allow-methods": "POST, OPTIONS",
      "access-control-allow-headers": request.headers()["access-control-request-headers"] ?? "*" };
    if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers });
    const target = request.headers()["x-amz-target"];
    requests.push(target);
    if (target?.endsWith(".InitiateAuth")) {
      const body = request.postDataJSON();
      expect(body.AuthFlow).toBe("USER_SRP_AUTH");
      expect(body.ClientId).toBe(clientId);
      expect(body.AuthParameters.USERNAME).toBe(username);
      expect(body.AuthParameters.SRP_A).toMatch(/^[a-fA-F0-9]+$/);
      expect(body.AuthParameters).not.toHaveProperty("PASSWORD");
      return route.fulfill({ headers, json: challenge ? {
        ChallengeName: "SMS_MFA", ChallengeParameters: { USER_ID_FOR_SRP: username, CODE_DELIVERY_DESTINATION: "***" },
        Session: "synthetic-challenge-secret",
      } : { AuthenticationResult: tokens } });
    }
    if (target?.endsWith(".RevokeToken")) return route.fulfill({ headers, json: {} });
    const body = request.postDataJSON();
    expect(body.ClientId).toBe(clientId);
    expect(body.Username).toBe(username);
    const delivery = { Destination: "m***@example.test", DeliveryMedium: "EMAIL", AttributeName: "email" };
    if (target?.endsWith(".SignUp")) {
      expect(body.Password).toBe("FixturePassword123!");
      expect(body.UserAttributes).toContainEqual({ Name: "email", Value: username });
      return route.fulfill({ headers, json: { UserConfirmed: false, UserSub: subject, CodeDeliveryDetails: delivery } });
    }
    if (target?.endsWith(".ResendConfirmationCode") || target?.endsWith(".ForgotPassword") && !target?.endsWith(".ConfirmForgotPassword"))
      return route.fulfill({ headers, json: { CodeDeliveryDetails: delivery } });
    if (target?.endsWith(".ConfirmSignUp") || target?.endsWith(".ConfirmForgotPassword")) {
      if (body.ConfirmationCode !== "123456") return route.fulfill({ status: 400, headers, json: { __type: "CodeMismatchException", message: "private fixture detail" } });
      if (target.endsWith(".ConfirmForgotPassword")) expect(body.Password).toBe("NewFixturePassword123!");
      return route.fulfill({ headers, json: {} });
    }
    return route.abort();
  });
  return requests;
}

export async function submitNativeLogin(page: Page) {
  await page.getByLabel("이메일").fill(username);
  await page.getByLabel("비밀번호").fill("FixturePassword123!");
  await page.getByRole("button", { name: "로그인", exact: true }).click();
}
