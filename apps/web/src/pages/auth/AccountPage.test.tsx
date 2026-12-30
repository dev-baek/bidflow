import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, expect, it, vi } from "vitest";
import { AuthProvider, useAuth } from "../../features/auth/auth-context";
import type { AccountAction, AccountResult } from "../../features/auth/account-flow";
import { AccountPage } from "./AccountPage";
import { LoginPage } from "./LoginPage";

afterEach(() => { cleanup(); vi.useRealTimers(); });

function setup(path: string, account = vi.fn(async (action: AccountAction): Promise<AccountResult> => {
  if (action.kind === "signup") return { kind: "verify" };
  if (action.kind === "resend") return { kind: "code-sent" };
  if (action.kind === "request-reset") return { kind: "reset-requested" };
  return { kind: "complete" };
})) {
  const native = { signIn: vi.fn(), clear: vi.fn(), account };
  function Session() {
    const { cognitoAccess } = useAuth();
    return <output aria-label="session">{cognitoAccess ? "authenticated" : "anonymous"}</output>;
  }
  render(<AuthProvider cognito={{ native }}><MemoryRouter initialEntries={[path]}>
    <Session />
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/signup" element={<AccountPage key="signup" mode="signup" />} />
      <Route path="/auth/verify-email" element={<AccountPage key="verify" mode="verify" />} />
      <Route path="/auth/reset-password" element={<AccountPage key="reset" mode="reset" />} />
    </Routes>
  </MemoryRouter></AuthProvider>);
  return { native, account };
}

const fill = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label, { exact: true }), { target: { value } });
const click = (name: string) => fireEvent.click(screen.getByRole("button", { name }));

it("validates before submitting, confirms an email on its own page, then returns to login without a session", async () => {
  const { account, native } = setup("/signup");
  expect(screen.queryByRole("link", { name: "이미 가입한 이메일 인증하기" })).not.toBeInTheDocument();
  fill("이메일", " member@example.test ");
  fill("비밀번호", " Pass123! ");
  fill("비밀번호 확인", "mismatch");
  click("회원가입");
  expect(screen.getByLabelText("비밀번호 확인")).toHaveAttribute("aria-invalid", "true");
  expect(account).not.toHaveBeenCalled();
  fill("비밀번호 확인", " Pass123! ");
  click("회원가입");
  await screen.findByRole("heading", { name: "이메일 인증" });
  expect(account).toHaveBeenCalledWith({ kind: "signup", email: "member@example.test", password: " Pass123! " });
  expect(screen.getByLabelText("이메일")).toHaveValue("member@example.test");
  fill("인증번호", "123456");
  click("인증 완료");
  expect(await screen.findByRole("heading", { name: "로그인" })).toBeVisible();
  expect(account).toHaveBeenLastCalledWith({ kind: "verify", email: "member@example.test", code: "123456" });
  expect(screen.getByLabelText("session")).toHaveTextContent("anonymous");
  expect(native.signIn).not.toHaveBeenCalled();
});

it("supports direct verification and resend cooldown without duplicate submissions", async () => {
  let finish!: (result: AccountResult) => void;
  const account = vi.fn((_action: AccountAction) => new Promise<AccountResult>(resolve => { finish = resolve; }));
  setup("/auth/verify-email", account);
  fill("이메일", "member@example.test");
  click("인증번호 재전송");
  expect(screen.getByRole("button", { name: "처리 중" })).toBeDisabled();
  expect(account).toHaveBeenCalledTimes(1);
  await act(async () => finish({ kind: "code-sent" }));
  expect(screen.getByRole("button", { name: /인증번호 재전송/ })).toBeDisabled();
  expect(screen.getByLabelText("session")).toHaveTextContent("anonymous");
});

it("requests and confirms password reset using an email and new password, not sign-in", async () => {
  const { account, native } = setup("/auth/reset-password");
  expect(screen.queryByRole("button", { name: "이미 인증번호가 있어요" })).not.toBeInTheDocument();
  fill("이메일", "member@example.test");
  click("인증번호 요청");
  await waitFor(() => expect(screen.getByLabelText("새 비밀번호")).toBeVisible());
  expect(screen.getByText(/복구할 수 있는 계정이라면/)).toHaveTextContent("가장 최근에 받은 번호");
  fill("인증번호", "123456");
  fill("새 비밀번호", "New123!pass");
  fill("비밀번호 확인", "New123!pass");
  click("비밀번호 재설정");
  await screen.findByRole("heading", { name: "로그인" });
  expect(account).toHaveBeenLastCalledWith({ kind: "confirm-reset", email: "member@example.test", code: "123456", password: "New123!pass" });
  expect(native.signIn).not.toHaveBeenCalled();
});

it("ignores a late result after leaving the form and prevents a new login until the account request finishes", async () => {
  let finish!: (result: AccountResult) => void;
  const { native, account } = setup("/signup", vi.fn(() => new Promise<AccountResult>(resolve => { finish = resolve; })));
  fill("이메일", "member@example.test");
  fill("비밀번호", "Pass123!");
  fill("비밀번호 확인", "Pass123!");
  click("회원가입");
  expect(account).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole("link", { name: "로그인으로 돌아가기" }));
  expect(await screen.findByRole("heading", { name: "로그인" })).toBeVisible();
  expect(screen.getByRole("button", { name: "인증 정리 중" })).toBeDisabled();
  await act(async () => finish({ kind: "verify" }));
  expect(screen.getByRole("heading", { name: "로그인" })).toBeVisible();
  expect(screen.getByRole("button", { name: "로그인" })).toBeEnabled();
  expect(native.signIn).not.toHaveBeenCalled();
  expect(screen.getByLabelText("session")).toHaveTextContent("anonymous");
});

it("requires a new request when a reset request response is lost", async () => {
  const account = vi.fn(async (): Promise<AccountResult> => ({ kind: "error", message: "요청 결과를 확인할 수 없습니다." }));
  setup("/auth/reset-password", account);
  fill("이메일", "member@example.test");
  click("인증번호 요청");
  expect(await screen.findByRole("alert")).toHaveTextContent("요청 결과를 확인할 수 없습니다.");
  expect(screen.queryByLabelText("인증번호")).not.toBeInTheDocument();
  expect(screen.queryByLabelText("새 비밀번호")).not.toBeInTheDocument();
  click("인증번호 요청");
  await waitFor(() => expect(account).toHaveBeenCalledTimes(2));
});

it("clears the previous code when requesting another recovery code", async () => {
  vi.useFakeTimers();
  setup("/auth/reset-password");
  fill("이메일", "member@example.test");
  await act(async () => click("인증번호 요청"));
  fill("인증번호", "123456");
  vi.setSystemTime(Date.now() + 30_000);
  await act(async () => vi.advanceTimersByTimeAsync(1_000));
  await act(async () => click("인증번호 재전송"));
  expect(screen.getByLabelText("인증번호")).toHaveValue("");
});
