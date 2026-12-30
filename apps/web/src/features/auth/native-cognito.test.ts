import { afterEach, expect, it, vi } from "vitest";
import { createNativeCognito } from "./native-cognito";
import { cognitoPoolId } from "./cognito-config";

const sdk = vi.hoisted(() => ({
  configure: vi.fn(), setStorage: vi.fn(), signIn: vi.fn(), fetchAuthSession: vi.fn(),
  signOut: vi.fn(), clear: vi.fn(),
  signUp: vi.fn(), confirmSignUp: vi.fn(), resendSignUpCode: vi.fn(), resetPassword: vi.fn(), confirmResetPassword: vi.fn(),
}));
vi.mock("aws-amplify", () => ({ Amplify: { configure: sdk.configure } }));
vi.mock("aws-amplify/auth", () => ({ signIn: sdk.signIn, fetchAuthSession: sdk.fetchAuthSession, signOut: sdk.signOut,
  signUp: sdk.signUp, confirmSignUp: sdk.confirmSignUp, resendSignUpCode: sdk.resendSignUpCode,
  resetPassword: sdk.resetPassword, confirmResetPassword: sdk.confirmResetPassword }));
vi.mock("aws-amplify/auth/cognito", () => ({ cognitoUserPoolsTokenProvider: { setKeyValueStorage: sdk.setStorage } }));
vi.mock("aws-amplify/utils", () => ({ sharedInMemoryStorage: { clear: sdk.clear } }));

const issuer = "https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-2_Fixture";
const config = { issuer, clientId: "publicclient" };
afterEach(() => vi.resetAllMocks());

it("uses public signup, confirmation, resend and recovery operations without auto sign-in", async () => {
  const native = createNativeCognito(config), email = "user@example.test";
  sdk.signUp.mockResolvedValue({ isSignUpComplete: false, nextStep: { signUpStep: "CONFIRM_SIGN_UP" } });
  sdk.confirmSignUp.mockResolvedValue({ isSignUpComplete: true, nextStep: { signUpStep: "DONE" } });
  sdk.resetPassword.mockResolvedValue({ nextStep: { resetPasswordStep: "CONFIRM_RESET_PASSWORD_WITH_CODE" } });
  expect(await native.account({ kind: "signup", email, password: " pass " })).toEqual({ kind: "verify" });
  expect(sdk.signUp).toHaveBeenCalledWith({ username: email, password: " pass ", options: { userAttributes: { email } } });
  expect(await native.account({ kind: "resend", email })).toEqual({ kind: "code-sent" });
  expect(sdk.resendSignUpCode).toHaveBeenCalledWith({ username: email });
  expect(await native.account({ kind: "verify", email, code: "123456" })).toEqual({ kind: "complete" });
  expect(sdk.confirmSignUp).toHaveBeenCalledWith({ username: email, confirmationCode: "123456" });
  expect(await native.account({ kind: "request-reset", email })).toEqual({ kind: "reset-requested" });
  expect(sdk.resetPassword).toHaveBeenCalledWith({ username: email });
  expect(await native.account({ kind: "confirm-reset", email, code: "123456", password: "new pass" })).toEqual({ kind: "complete" });
  expect(sdk.confirmResetPassword).toHaveBeenCalledWith({ username: email, confirmationCode: "123456", newPassword: "new pass" });
  expect(sdk.signIn).not.toHaveBeenCalled();
  expect(sdk.fetchAuthSession).not.toHaveBeenCalled();
});

it("derives the pool from an exact AWS regional issuer, not an arbitrary URL", () => {
  expect(cognitoPoolId(issuer)).toBe("ap-northeast-2_Fixture");
  for (const invalid of [
    "https://example.test/ap-northeast-2_Fixture",
    "https://cognito-idp.ap-northeast-2.amazonaws.com/ap-northeast-1_Fixture",
    issuer + "/other", issuer + "?secret=x", issuer.replace("https:", "http:"),
  ]) expect(() => cognitoPoolId(invalid)).toThrow();
});

it("performs SRP and reads only the valid access token after completed sign-in", async () => {
  const exp = Math.floor(Date.now() / 1000) + 60;
  sdk.signIn.mockResolvedValue({ isSignedIn: true, nextStep: { signInStep: "DONE" } });
  sdk.fetchAuthSession.mockResolvedValue({ tokens: { accessToken: {
    payload: { iss: issuer, client_id: config.clientId, token_use: "access", sub: "member", exp },
    toString: () => "header.payload.signature",
  }, idToken: { toString: () => "unused-id" } } });
  const native = createNativeCognito(config);
  expect(await native.signIn("user@example.test", " pass ")).toEqual({
    kind: "authenticated", session: { accessToken: "header.payload.signature", expiresAt: exp * 1000 },
  });
  expect(sdk.configure).toHaveBeenCalledWith({ Auth: { Cognito: {
    userPoolId: "ap-northeast-2_Fixture", userPoolClientId: config.clientId, loginWith: { email: true },
  } } });
  expect(sdk.setStorage.mock.invocationCallOrder[0]).toBeLessThan(sdk.signIn.mock.invocationCallOrder[0]!);
  expect(sdk.configure.mock.invocationCallOrder[0]).toBeLessThan(sdk.setStorage.mock.invocationCallOrder[0]!);
  expect(sdk.signIn).toHaveBeenCalledWith({ username: "user@example.test", password: " pass ", options: { authFlowType: "USER_SRP_AUTH" } });
  expect(sdk.fetchAuthSession).toHaveBeenCalledTimes(1);
});

it.each([
  ["CONFIRM_SIGN_UP", "verify"], ["RESET_PASSWORD", "reset"],
  ["CONFIRM_SIGN_IN_WITH_TOTP_CODE", "unsupported"],
])("does not fetch tokens when the SDK reports %s", async (step, kind) => {
  sdk.signIn.mockResolvedValue({ isSignedIn: false, nextStep: { signInStep: step } });
  expect(await createNativeCognito(config).signIn("user@example.test", "password")).toEqual({ kind });
  expect(sdk.fetchAuthSession).not.toHaveBeenCalled();
});

it("fails closed for missing or mismatched access claims and clears memory even if logout fails", async () => {
  sdk.signIn.mockResolvedValue({ isSignedIn: true, nextStep: { signInStep: "DONE" } });
  sdk.fetchAuthSession.mockResolvedValue({ tokens: { accessToken: { payload: { iss: issuer, client_id: "other" } } } });
  const native = createNativeCognito(config);
  await expect(native.signIn("user@example.test", "password")).rejects.toThrow();
  sdk.signOut.mockRejectedValue(new Error("network"));
  await expect(native.clear()).rejects.toThrow();
  expect(sdk.clear).toHaveBeenCalledTimes(1);
});
