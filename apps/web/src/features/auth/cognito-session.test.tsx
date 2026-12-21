import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Navigate, Route, Routes, useNavigate } from "react-router-dom";
import { afterEach, expect, it, vi } from "vitest";
import { AuthProvider, useAuth } from "./auth-context";
import { LoginPage } from "../../pages/auth/LoginPage";
import { AccountPage } from "../../pages/auth/AccountPage";
import { HomePage } from "../../pages/home/HomePage";
import { SiteLayout } from "../../app/SiteLayout";
import { RequireAuthenticated } from "../../pages/auth/RequireAuthenticated";
import { createProtectedApiClient, type AccessTokenSource } from "../../shared/api/api-client";
import type { NativeLoginResult } from "./native-cognito";

afterEach(() => { cleanup(); vi.useRealTimers(); });

function setup(nativeSignIn = vi.fn(async (): Promise<NativeLoginResult> => ({
  kind: "authenticated", session: { accessToken: "native-token", expiresAt: Date.now() + 60_000 },
})), route = "/login") {
  const nativeClear = vi.fn(async () => {});
  const account = vi.fn();
  let access: AccessTokenSource | undefined;
  function Controls() {
    const { signOut, state, cognitoAccess } = useAuth();
    const navigate = useNavigate();
    access = cognitoAccess;
    return <>
      <output aria-label="session state">{state.mode}</output>
      <button onClick={signOut}>세션 지우기</button>
      <button onClick={() => { signOut(); navigate("/login"); }}>다시 인증</button>
    </>;
  }
  render(<AuthProvider cognito={{ native: { signIn: nativeSignIn, clear: nativeClear, account } }}>
    <MemoryRouter initialEntries={[route]}>
      <Controls />
      <Routes>
        <Route path="/login" element={<LoginPage />} />
        <Route path="/auth/callback" element={<Navigate to="/login" replace />} />
        <Route path="/signup" element={<AccountPage mode="signup" />} />
        <Route path="/auth/verify-email" element={<AccountPage mode="verify" />} />
        <Route path="/auth/reset-password" element={<AccountPage mode="reset" />} />
        <Route element={<SiteLayout />}>
          <Route path="/" element={<HomePage />} />
          <Route element={<RequireAuthenticated />}>
            <Route path="/listings/new" element={<p>보호된 등록 폼</p>} />
          </Route>
        </Route>
      </Routes>
    </MemoryRouter>
  </AuthProvider>);
  return { nativeSignIn, nativeClear, account, access: () => access! };
}

function submitLogin() {
  fireEvent.change(screen.getByLabelText("이메일"), { target: { value: "  member@example.test " } });
  fireEvent.change(screen.getByLabelText("비밀번호"), { target: { value: " password " } });
  fireEvent.click(screen.getByRole("button", { name: "로그인" }));
}

it("authenticates on BidFlow and signs out without exposing any token", async () => {
  const { nativeSignIn, nativeClear, access } = setup();
  expect(screen.queryByLabelText("테스트 사용자 ID")).not.toBeInTheDocument();
  submitLogin();
  await screen.findByRole("button", { name: "로그아웃" });
  expect(nativeSignIn).toHaveBeenCalledWith("member@example.test", " password ");
  expect(access().token()).toBe("native-token");
  expect(screen.queryByText("native-token")).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "로그아웃" }));
  await waitFor(() => expect(nativeClear).toHaveBeenCalledTimes(1));
  expect(screen.getByLabelText("session state")).toHaveTextContent("ANONYMOUS");
});

it.each([["verify", "이메일 인증"], ["reset", "비밀번호 재설정"], ["unsupported", "지원하지 않는 인증"]] as const)(
  "does not authenticate unfinished sign-in (%s)", async (kind, message) => {
    const { access } = setup(vi.fn(async () => ({ kind })));
    submitLogin();
    expect(await screen.findByRole("alert")).toHaveTextContent(message);
    expect(access()).toBeUndefined();
    expect(screen.getByLabelText("비밀번호")).toHaveValue("");
  },
);

it("opens the own confirmation page on explicit action for an unconfirmed user", async () => {
  const { account } = setup(vi.fn(async () => ({ kind: "verify" })));
  submitLogin();
  const confirm = await screen.findByRole("button", { name: "이메일 인증 계속하기" });
  await waitFor(() => expect(confirm).toBeEnabled());
  fireEvent.click(confirm);
  expect(await screen.findByRole("heading", { name: "이메일 인증" })).toBeVisible();
  expect(screen.getByLabelText("이메일")).toHaveValue("member@example.test");
  expect(account).not.toHaveBeenCalled();
});

it("serializes native calls and clears cancelled late results before another login", async () => {
  let finish!: (result: NativeLoginResult) => void;
  const signIn = vi.fn(() => new Promise<NativeLoginResult>(resolve => { finish = resolve; }));
  const { nativeClear, access } = setup(signIn);
  submitLogin();
  expect(screen.getByRole("button", { name: "로그인 중" })).toBeDisabled();
  fireEvent.click(screen.getByText("세션 지우기"));
  expect(screen.getByRole("button", { name: "인증 정리 중" })).toBeDisabled();
  await act(async () => finish({ kind: "authenticated", session: { accessToken: "late", expiresAt: Date.now()+60_000 } }));
  await waitFor(() => expect(nativeClear).toHaveBeenCalledTimes(1));
  expect(access()).toBeUndefined();
  expect(screen.getByRole("button", { name: "로그인" })).toBeEnabled();
  expect(signIn).toHaveBeenCalledTimes(1);
});

it.each([["이메일 회원가입", "회원가입"], ["비밀번호 재설정", "비밀번호 재설정"]] as const)(
  "opens %s locally without starting an SDK request", async (label, heading) => {
    const { nativeSignIn, account } = setup();
    fireEvent.click(screen.getByRole("button", { name: label }));
    expect(await screen.findByRole("heading", { name: heading })).toBeVisible();
    expect(nativeSignIn).not.toHaveBeenCalled();
    expect(account).not.toHaveBeenCalled();
  },
);

it("returns an obsolete callback to login without authentication", async () => {
  const { nativeSignIn, account } = setup(undefined, "/auth/callback?code=old&state=old");
  expect(await screen.findByRole("heading", { name: "로그인" })).toBeVisible();
  expect(nativeSignIn).not.toHaveBeenCalled();
  expect(account).not.toHaveBeenCalled();
});

it("mounts protected UI for the authenticated subject", async () => {
  setup();
  submitLogin();
  fireEvent.click(await screen.findByRole("link", { name: "상품 등록하기" }));
  expect(screen.getByText("보호된 등록 폼")).toBeInTheDocument();
});

it("ignores delayed 401 from an older session but expires the current session on 401", async () => {
  const { access, nativeClear } = setup();
  submitLogin();
  await screen.findByRole("button", { name: "로그아웃" });
  const oldAccess = access();
  let finish!: (response: Response) => void;
  const oldClient = createProtectedApiClient("https://api.example.test",
    () => new Promise(resolve => { finish = resolve; }), oldAccess);
  const oldRequest = oldClient.get("/api/v1/me").catch(error => error);
  fireEvent.click(screen.getByText("다시 인증"));
  await waitFor(() => expect(screen.getByRole("button", { name: "로그인" })).toBeEnabled());
  submitLogin();
  await waitFor(() => expect(access()).not.toBe(oldAccess));
  await waitFor(() => expect(access()?.token()).toBe("native-token"));
  expect(oldAccess.token()).toBeUndefined();
  await act(async () => { finish(new Response(null, { status: 401 })); await oldRequest; });
  expect(screen.getByLabelText("session state")).toHaveTextContent("AUTHENTICATED");
  const currentClient = createProtectedApiClient("https://api.example.test",
    async () => new Response(null, { status: 401 }), access());
  await act(async () => { await expect(currentClient.get("/api/v1/me")).rejects.toMatchObject({ status: 401 }); });
  expect(screen.getByLabelText("session state")).toHaveTextContent("EXPIRED");
  await waitFor(() => expect(nativeClear).toHaveBeenCalledTimes(2));
});

it("does not expose SDK login errors", async () => {
  setup(vi.fn(async () => { throw Error("private detail"); }));
  submitLogin();
  expect(await screen.findByRole("alert")).toHaveTextContent("로그인에 실패했습니다.");
  expect(screen.queryByText("private detail")).not.toBeInTheDocument();
});

it("rejects an already expired session", async () => {
  setup(vi.fn(async () => ({ kind: "authenticated", session: { accessToken: "expired-token", expiresAt: Date.now()-1 } })));
  submitLogin();
  expect(await screen.findByRole("alert")).toHaveTextContent("세션이 만료되었습니다.");
});

it("clears a Cognito session when its timer expires", async () => {
  vi.useFakeTimers();
  setup(vi.fn(async () => ({ kind: "authenticated", session: { accessToken: "test", expiresAt: Date.now()+500 } })));
  await act(async () => submitLogin());
  expect(screen.getByLabelText("session state")).toHaveTextContent("AUTHENTICATED");
  await act(async () => { await vi.advanceTimersByTimeAsync(500); });
  expect(screen.getByLabelText("session state")).toHaveTextContent("EXPIRED");
});
