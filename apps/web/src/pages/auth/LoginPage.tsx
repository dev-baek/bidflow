import { useEffect, useRef, useState, type FormEvent } from "react";
import { Link, Navigate, useLocation, useNavigate } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { StatusMessage } from "../../shared/ui/Feedback";
import { AuthLayout } from "./AuthLayout";
import { validateEmail } from "../../features/auth/account-flow";

export function LoginPage() {
  const { state, signInNative, nativeBusy, accountHint, rememberAccount } = useAuth();
  const location = useLocation();
  const navigate = useNavigate();
  const [email, setEmail] = useState(accountHint?.email ?? "");
  const [password, setPassword] = useState("");
  const [errors, setErrors] = useState<{ email?: string; password?: string }>({});
  const emailInput = useRef<HTMLInputElement>(null);
  const passwordInput = useRef<HTMLInputElement>(null);
  const errorPanel = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (state.mode === "FAILED") errorPanel.current?.focus();
  }, [state]);

  const pending = state.mode === "AUTHENTICATING";
  const disabled = pending || nativeBusy;
  function goToAccount(path: string, purpose: "verify" | "reset") {
    setPassword("");
    const hint = email.trim();
    rememberAccount({ email: hint, purpose,
      resendAt: accountHint?.email === hint && accountHint.purpose === purpose ? accountHint.resendAt : 0 });
    navigate(path);
  }
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (disabled) return;
    const next = validateLogin(email, password);
    setErrors(next);
    if (next.email || next.password) {
      (next.email ? emailInput : passwordInput).current?.focus();
      return;
    }
    setPassword("");
    void signInNative(email.trim(), password);
  }

  if (state.mode === "AUTHENTICATED") return <Navigate to="/" replace />;

  return <AuthLayout title="로그인">
    <p className="auth-panel__intro">입찰하거나 상품을 등록하려면 로그인하세요.</p>
    {location.state?.from === "/listings/new" && state.mode !== "EXPIRED" &&
      <StatusMessage kind="warning">상품을 등록하려면 먼저 로그인해 주세요.</StatusMessage>}
    {state.mode === "EXPIRED" &&
      <StatusMessage kind="error">세션이 만료되었습니다. 다시 로그인하세요.</StatusMessage>}
    {location.state?.notice === "verified" && <StatusMessage kind="success">이메일 인증이 완료되었습니다. 로그인하세요.</StatusMessage>}
    {location.state?.notice === "signup" && <StatusMessage kind="success">회원가입이 완료되었습니다. 로그인하세요.</StatusMessage>}
    {location.state?.notice === "reset" && <StatusMessage kind="success">비밀번호 재설정이 완료되었습니다. 로그인하세요.</StatusMessage>}

    {state.mode === "FAILED" && <div ref={errorPanel} tabIndex={-1}><StatusMessage kind="error">{state.message}</StatusMessage></div>}
    {disabled && <StatusMessage kind="loading">{pending ? "로그인하고 있습니다." : "인증을 정리하고 있습니다."}</StatusMessage>}
    <form className="auth-form" aria-label="로그인" noValidate onSubmit={submit}>
      <Field id="login-email" label="이메일" error={errors.email}>
        {control => <input {...control} ref={emailInput} type="email" autoComplete="email" required disabled={disabled}
          value={email} onChange={event => { setEmail(event.target.value); setErrors(previous => ({ ...previous, email: undefined })); }} />}
      </Field>
      <Field id="login-password" label="비밀번호" error={errors.password}>
        {control => <input {...control} ref={passwordInput} type="password" autoComplete="current-password" required disabled={disabled}
          value={password} onChange={event => { setPassword(event.target.value); setErrors(previous => ({ ...previous, password: undefined })); }} />}
      </Field>
      <Button type="submit" size="lg" pendingLabel={disabled ? (pending ? "로그인 중" : "인증 정리 중") : undefined}>로그인</Button>
    </form>
    {state.mode === "FAILED" && state.recovery === "verify" &&
      <Button variant="secondary" disabled={disabled} onClick={() => goToAccount("/auth/verify-email", "verify")}>이메일 인증 계속하기</Button>}
    <Button size="lg" variant="secondary" disabled={disabled} onClick={() => goToAccount("/signup", "verify")}>
      이메일 회원가입
    </Button>
    <Button variant="ghost" disabled={disabled} onClick={() => goToAccount("/auth/reset-password", "reset")}>
      비밀번호 재설정
    </Button>
    {!disabled && <Link className="ui-button ui-button--ghost ui-button--md" to="/auth/verify-email"
      onClick={() => rememberAccount({ email: email.trim(), purpose: "verify",
        resendAt: accountHint?.purpose === "verify" && accountHint.email === email.trim() ? accountHint.resendAt : 0 })}>
      이미 가입한 이메일 인증하기
    </Link>}
  </AuthLayout>;
}

export function validateLogin(email: string, password: string) {
  return {
    email: validateEmail(email),
    password: password.length ? undefined : "비밀번호를 입력하세요.",
  };
}
