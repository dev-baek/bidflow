import { describe, expect, it } from "vitest";
import { accountError, validateEmail, validatePasswordPair, validateCode, signupResult, resetResult } from "./account-flow";

describe("account form and Cognito result policy", () => {
  it("trims email for validation without changing a password or accepting mismatched confirmation", () => {
    expect(validateEmail(" member@example.test ")).toBeUndefined();
    expect(validateEmail("not-an-email")).toBeTruthy();
    expect(validatePasswordPair(" pass ", "pass")).toHaveProperty("confirmation", "비밀번호가 일치하지 않습니다.");
    expect(validatePasswordPair(" Pass123! ", " Pass123! ")).toEqual({});
    expect(validateCode("123456")).toBeUndefined();
    expect(validateCode("")).toBeTruthy();
  });

  it("distinguishes requested confirmation from completion and never accepts auto sign-in", () => {
    expect(signupResult(false, "CONFIRM_SIGN_UP")).toEqual({ kind: "verify" });
    expect(signupResult(true, "DONE")).toEqual({ kind: "complete" });
    expect(signupResult(false, "DONE")).toMatchObject({ kind: "error" });
    expect(signupResult(true, "COMPLETE_AUTO_SIGN_IN")).toMatchObject({ kind: "error" });
    expect(resetResult("CONFIRM_RESET_PASSWORD_WITH_CODE")).toEqual({ kind: "reset-requested" });
    expect(resetResult("DONE")).toEqual({ kind: "complete" });
  });

  it("never exposes account existence or raw SDK errors", () => {
    const sensitive = "raw secret";
    expect(accountError("signup", { name: "UsernameExistsException", message: sensitive }))
      .toEqual(accountError("signup", new Error(sensitive)));
    for (const name of ["UserNotFoundException", "InvalidParameterException"]) {
      expect(accountError("request-reset", { name, message: sensitive }))
        .toEqual(resetResult("CONFIRM_RESET_PASSWORD_WITH_CODE"));
    }
    expect(accountError("request-reset", { name: "LimitExceededException" })).toMatchObject({ kind: "error" });
    expect(accountError("verify", { name: "CodeMismatchException", message: sensitive })).toMatchObject({ kind: "error", message: expect.stringContaining("인증번호") });
    expect(JSON.stringify(accountError("confirm-reset", new Error(sensitive)))).not.toContain(sensitive);
  });
});
