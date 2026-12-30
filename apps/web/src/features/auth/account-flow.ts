export type AccountAction =
  | { kind: "signup"; email: string; password: string }
  | { kind: "verify"; email: string; code: string }
  | { kind: "resend" | "request-reset"; email: string }
  | { kind: "confirm-reset"; email: string; code: string; password: string };
export type AccountResult =
  | { kind: "verify" | "code-sent" | "reset-requested" | "complete" }
  | { kind: "error"; message: string };
export type AccountHint = { email: string; purpose: "verify" | "reset"; resendAt: number };

export function validateEmail(email: string): string | undefined {
  return /^[^\s@]+@[^\s@]+$/.test(email.trim()) ? undefined : "이메일 주소를 확인하세요.";
}

export function validatePasswordPair(password: string, confirmation: string): { password?: string; confirmation?: string } {
  return {
    ...(!password ? { password: "비밀번호를 입력하세요." } : {}),
    ...(password !== confirmation ? { confirmation: "비밀번호가 일치하지 않습니다." } : {}),
  };
}

export function validateCode(code: string): string | undefined {
  return /^\d{6}$/.test(code.trim()) ? undefined : "6자리 인증번호를 입력하세요.";
}

const unsupported = (): AccountResult => ({ kind: "error", message: "인증 단계를 완료하지 못했습니다. 다시 시도하거나 운영자에게 문의하세요." });
export function signupResult(complete: boolean, step: string): AccountResult {
  if (!complete && step === "CONFIRM_SIGN_UP") return { kind: "verify" };
  return complete && step === "DONE" ? { kind: "complete" } : unsupported();
}

export function resetResult(step: string): AccountResult {
  if (step === "CONFIRM_RESET_PASSWORD_WITH_CODE") return { kind: "reset-requested" };
  return step === "DONE" ? { kind: "complete" } : unsupported();
}

export function accountError(action: AccountAction["kind"], error: unknown): AccountResult {
  const name = typeof error === "object" && error !== null && "name" in error ? error.name : "";
  // Cognito can simulate delivery or reject a request when the account cannot receive a recovery code.
  if (action === "request-reset" && (name === "UserNotFoundException" || name === "InvalidParameterException"))
    return { kind: "reset-requested" };
  if (name === "CodeMismatchException" || name === "ExpiredCodeException")
    return { kind: "error", message: "인증번호가 올바르지 않거나 만료되었습니다. 확인하거나 다시 요청하세요." };
  if (name === "InvalidPasswordException" || name === "PasswordHistoryPolicyViolationException")
    return { kind: "error", message: "비밀번호 정책에 맞는 다른 비밀번호를 입력하세요." };
  if (name === "LimitExceededException" || name === "TooManyRequestsException" || name === "TooManyFailedAttemptsException")
    return { kind: "error", message: "요청이 너무 많습니다. 잠시 후 다시 시도하세요." };
  return { kind: "error", message: action === "signup"
    ? "가입을 완료했는지 확인할 수 없습니다. 이메일 인증, 로그인 또는 비밀번호 재설정을 시도하세요."
    : "요청을 완료했는지 확인할 수 없습니다. 입력 내용을 확인하거나 다시 시도하세요." };
}
