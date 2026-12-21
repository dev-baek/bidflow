import { useEffect, useRef, useState, type FormEvent } from "react";
import { Link, Navigate, useNavigate } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { validateEmail, validatePasswordPair, validateCode, type AccountAction } from "../../features/auth/account-flow";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { StatusMessage } from "../../shared/ui/Feedback";
import { AuthLayout } from "./AuthLayout";

type Mode = "signup" | "verify" | "reset";
type Errors = { email?: string; code?: string; password?: string; confirmation?: string };
const titles = { signup: "회원가입", verify: "이메일 인증", reset: "비밀번호 재설정" } as const;

export function AccountPage({ mode }: { mode: Mode }) {
  const { state, nativeBusy, requestAccount, accountHint, rememberAccount } = useAuth();
  const navigate = useNavigate();
  const [email, setEmail] = useState(accountHint?.email ?? "");
  const [password, setPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [code, setCode] = useState("");
  const [resetCode, setResetCode] = useState(false);
  const [errors, setErrors] = useState<Errors>({});
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [resendAt, setResendAt] = useState(accountHint?.purpose === mode ? accountHint.resendAt : 0);
  const [now, setNow] = useState(Date.now);
  const active = useRef(true);
  const submitting = useRef(false);
  const form = useRef<HTMLFormElement>(null);
  const errorPanel = useRef<HTMLDivElement>(null);
  const remaining = Math.max(0, Math.ceil((resendAt - now) / 1000));

  useEffect(() => {
    active.current = true;
    return () => { active.current = false; };
  }, []);
  useEffect(() => {
    if (!remaining) return;
    const timer = setTimeout(() => setNow(Date.now()), 1000);
    return () => clearTimeout(timer);
  }, [remaining, now]);
  useEffect(() => { if (error) errorPanel.current?.focus(); }, [error]);

  if (state.mode === "AUTHENTICATED") return <Navigate to="/" replace />;

  function validate(fields: Errors) {
    setErrors(fields);
    const first = (Object.keys(fields) as (keyof Errors)[]).find(field => fields[field]);
    if (first) form.current?.querySelector<HTMLElement>("#account-" + first)?.focus();
    return !first;
  }

  function remember(purpose: "verify" | "reset", sent = false) {
    const previous = accountHint?.purpose === purpose && accountHint.email === email.trim() ? accountHint.resendAt : 0;
    const retry = sent ? Date.now() + 30_000 : Math.max(previous, mode === purpose ? resendAt : 0);
    rememberAccount({ email: email.trim(), purpose, resendAt: retry });
    if (sent) { setResendAt(retry); setNow(Date.now()); }
  }

  async function run(action: AccountAction) {
    if (nativeBusy || submitting.current) return;
    submitting.current = true;
    setError(""); setNotice("");
    setPassword(""); setConfirmation(""); setCode("");
    try {
      const result = await requestAccount(action);
      if (!active.current) return;
      if (result.kind === "error") { setError(result.message); return; }
      if (result.kind === "verify") {
        remember("verify", action.kind === "signup");
        if (mode === "signup") navigate("/auth/verify-email");
        else setNotice("이메일 인증을 완료해 주세요.");
        return;
      }
      if (result.kind === "code-sent") {
        remember(mode === "verify" ? "verify" : "reset", true);
        if (mode === "reset") setResetCode(true);
        setNotice("입력한 이메일로 인증번호가 발송되었는지 확인해 주세요.");
        return;
      }
      rememberAccount({ email: action.email, purpose: mode === "reset" ? "reset" : "verify", resendAt: 0 });
      navigate("/login", { replace: true, state: { notice: mode === "reset" ? "reset" : mode === "verify" ? "verified" : "signup" } });
    } finally { submitting.current = false; }
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (mode === "signup") {
      if (validate({ email: validateEmail(email), ...validatePasswordPair(password, confirmation) }))
        void run({ kind: "signup", email: email.trim(), password });
    } else if (mode === "verify") {
      if (validate({ email: validateEmail(email), code: validateCode(code) }))
        void run({ kind: "verify", email: email.trim(), code: code.trim() });
    } else if (resetCode) {
      if (validate({ email: validateEmail(email), code: validateCode(code), ...validatePasswordPair(password, confirmation) }))
        void run({ kind: "confirm-reset", email: email.trim(), code: code.trim(), password });
    } else if (!remaining && validate({ email: validateEmail(email) })) {
      void run({ kind: "request-reset", email: email.trim() });
    }
  }

  function resend() {
    if (!remaining && validate({ email: validateEmail(email) }))
      void run({ kind: mode === "verify" ? "resend" : "request-reset", email: email.trim() });
  }
  const codeVisible = mode === "verify" || (mode === "reset" && resetCode);
  const passwordVisible = mode === "signup" || (mode === "reset" && resetCode);
  const label = mode === "signup" ? "회원가입" : mode === "verify" ? "인증 완료" : resetCode ? "비밀번호 재설정" : "인증번호 요청";
  return <AuthLayout title={titles[mode]}>
    <p className="auth-panel__intro">{mode === "signup" ? "이메일로 가입하고 인증을 완료하세요."
      : mode === "verify" ? "이메일로 받은 인증번호를 입력하세요." : "이메일 인증 후 새 비밀번호를 설정하세요."}</p>
    {error && <div ref={errorPanel} tabIndex={-1}><StatusMessage kind="error">{error}</StatusMessage></div>}
    {notice && <StatusMessage kind="success">{notice}</StatusMessage>}
    {nativeBusy && <StatusMessage kind="loading">인증 요청을 처리하고 있습니다.</StatusMessage>}
    <form ref={form} className="auth-form" aria-label={titles[mode]} noValidate onSubmit={submit}>
      <Field id="account-email" label="이메일" error={errors.email}>
        {control => <input {...control} type="email" autoComplete="email" required disabled={nativeBusy || resetCode}
          value={email} onChange={event => { setEmail(event.target.value); setErrors(previous => ({ ...previous, email: undefined })); }} />}
      </Field>
      {codeVisible && <Field id="account-code" label="인증번호" error={errors.code}>
        {control => <input {...control} inputMode="numeric" autoComplete="one-time-code" required disabled={nativeBusy}
          value={code} onChange={event => { setCode(event.target.value); setErrors(previous => ({ ...previous, code: undefined })); }} />}
      </Field>}
      {passwordVisible && <>
        <Field id="account-password" label={mode === "reset" ? "새 비밀번호" : "비밀번호"}
          description="8자 이상, 대소문자·숫자·특수문자를 포함하는 비밀번호를 권장합니다." error={errors.password}>
          {control => <input {...control} type="password" autoComplete="new-password" required disabled={nativeBusy}
            value={password} onChange={event => { setPassword(event.target.value); setErrors(previous => ({ ...previous, password: undefined })); }} />}
        </Field>
        <Field id="account-confirmation" label="비밀번호 확인" error={errors.confirmation}>
          {control => <input {...control} type="password" autoComplete="new-password" required disabled={nativeBusy}
            value={confirmation} onChange={event => { setConfirmation(event.target.value); setErrors(previous => ({ ...previous, confirmation: undefined })); }} />}
        </Field>
      </>}
      <Button type="submit" size="lg" pendingLabel={nativeBusy ? "처리 중" : undefined}
        disabled={mode === "reset" && !resetCode && remaining > 0}>{label}</Button>
      {codeVisible && <Button variant="secondary" disabled={nativeBusy || remaining > 0} onClick={resend}>
        인증번호 재전송{remaining > 0 ? ` (${remaining}초)` : ""}
      </Button>}
      {mode === "reset" && !resetCode && <Button variant="ghost" disabled={nativeBusy} onClick={() => {
        if (validate({ email: validateEmail(email) })) setResetCode(true);
      }}>이미 인증번호가 있어요</Button>}
      {mode === "reset" && resetCode && <Button variant="ghost" disabled={nativeBusy} onClick={() => {
        setResetCode(false); setCode(""); setPassword(""); setConfirmation(""); setErrors({}); setError(""); setNotice("");
      }}>이메일 수정</Button>}
    </form>
    {mode === "signup" && <Link className="ui-button ui-button--secondary ui-button--lg" to="/auth/verify-email"
      onClick={() => remember("verify")}>이미 가입한 이메일 인증하기</Link>}
    {mode !== "reset" && <Link className="ui-button ui-button--ghost ui-button--md" to="/auth/reset-password"
      onClick={() => remember("reset")}>비밀번호 재설정</Link>}
    <Link className="ui-button ui-button--ghost ui-button--md" to="/login">로그인으로 돌아가기</Link>
  </AuthLayout>;
}
