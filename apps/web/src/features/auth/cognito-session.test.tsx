import { act, cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, expect, it, vi } from "vitest";
import { AuthProvider, useAuth } from "./auth-context";
import { CognitoCallbackPage } from "../../pages/auth/CognitoCallbackPage";
import { LoginPage } from "../../pages/auth/LoginPage";
import { HomePage } from "../../pages/home/HomePage";
import { SiteLayout } from "../../app/SiteLayout";
import { RequireAuthenticated } from "../../pages/auth/RequireAuthenticated";
import { createProtectedApiClient, type AccessTokenSource } from "../../shared/api/api-client";
import type { NativeLoginResult } from "./native-cognito";

afterEach(cleanup);

function setup(route: string, complete = vi.fn(async () => ({
  accessToken: "private-token", expiresAt: Date.now() + 60_000,
})), nativeSignIn = vi.fn(async (): Promise<NativeLoginResult> => ({
  kind: "authenticated", session: { accessToken: "native-token", expiresAt: Date.now() + 60_000 },
}))) {
  const redirect = vi.fn(), clear = vi.fn(), begin = vi.fn(async () => "https://login.example.test/oauth2/authorize");
  const nativeClear = vi.fn(async () => {});
  const logoutUrl = "https://login.example.test/logout";
  let access: AccessTokenSource | undefined;
  function Controls() {
    const { signOut, state, cognitoAccess, completeCognito } = useAuth();
    access = cognitoAccess;
    return <>
      <output aria-label="session state">{state.mode}</output>
      <button onClick={signOut}>세션 지우기</button>
      <button onClick={() => void completeCognito("https://example.test/auth/callback")}>다시 인증</button>
    </>;
  }
  render(<AuthProvider cognito={{ flow: { begin, complete, clear }, logoutUrl, redirect, native: { signIn: nativeSignIn, clear: nativeClear } }}>
    <MemoryRouter initialEntries={[route]}>
      <Controls />
      <Routes>
        <Route path="/login" element={<LoginPage />} />
        <Route path="/auth/callback" element={<CognitoCallbackPage />} />
        <Route element={<SiteLayout />}>
          <Route path="/" element={<HomePage />} />
          <Route element={<RequireAuthenticated />}>
            <Route path="/listings/new" element={<p>보호된 등록 폼</p>} />
          </Route>
        </Route>
      </Routes>
    </MemoryRouter>
  </AuthProvider>);
  return { begin, complete, clear, redirect, logoutUrl, nativeSignIn, nativeClear, access: () => access! };
}

function submitLogin() {
  fireEvent.change(screen.getByLabelText("이메일"), { target: { value: "  member@example.test " } });
  fireEvent.change(screen.getByLabelText("비밀번호"), { target: { value: " password " } });
  fireEvent.click(screen.getByRole("button", { name: "로그인" }));
}

it("logs in on BidFlow without redirecting or accepting a developer ID", async () => {
  const { nativeSignIn, nativeClear, begin, redirect, access } = setup("/login");
  expect(screen.queryByLabelText("테스트 사용자 ID")).not.toBeInTheDocument();
  expect(screen.getByLabelText("session state")).toHaveTextContent("ANONYMOUS");
  submitLogin();
  await screen.findByRole("button", { name: "로그아웃" });
  expect(nativeSignIn).toHaveBeenCalledWith("member@example.test", " password ");
  expect(access().token()).toBe("native-token");
  expect(begin).not.toHaveBeenCalled();
  expect(redirect).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole("button", { name: "로그아웃" }));
  await waitFor(() => expect(nativeClear).toHaveBeenCalledTimes(1));
  expect(screen.getByLabelText("session state")).toHaveTextContent("ANONYMOUS");
  expect(redirect).not.toHaveBeenCalled();
});

it("invalidates native access immediately on a 401 and clears SDK memory before a new login", async () => {
  const { nativeClear, access, redirect } = setup("/login");
  submitLogin();
  await screen.findByRole("button", { name: "로그아웃" });
  const previous = access();
  await act(async () => previous.unauthorized());
  expect(previous.token()).toBeUndefined();
  await waitFor(() => expect(nativeClear).toHaveBeenCalledTimes(1));
  expect(screen.getByLabelText("session state")).toHaveTextContent("EXPIRED");
  expect(redirect).not.toHaveBeenCalled();
});

it.each([["verify", "이메일 인증"], ["reset", "비밀번호 재설정"], ["unsupported", "지원하지 않는 인증"]] as const)(
  "does not authenticate an unfinished native sign-in (%s)", async (kind, message) => {
    const { redirect, access } = setup("/login", undefined, vi.fn(async () => ({ kind })));
    submitLogin();
    expect(await screen.findByRole("alert")).toHaveTextContent(message);
    expect(access()).toBeUndefined();
    expect(redirect).not.toHaveBeenCalled();
    expect(screen.getByLabelText("비밀번호")).toHaveValue("");
  },
);

it("opens the temporary hosted confirmation only on the unconfirmed user's explicit action", async () => {
  const { begin, redirect } = setup("/login", undefined, vi.fn(async () => ({ kind: "verify" })));
  expect(screen.queryByRole("button", { name: "이메일 인증 계속하기" })).not.toBeInTheDocument();
  submitLogin();
  const confirm = await screen.findByRole("button", { name: "이메일 인증 계속하기" });
  await waitFor(() => expect(confirm).toBeEnabled());
  expect(redirect).not.toHaveBeenCalled();
  fireEvent.click(confirm);
  await waitFor(() => expect(begin).toHaveBeenCalledWith("login"));
  expect(redirect).toHaveBeenCalledTimes(1);
});

it("serializes native calls, clears a cancelled late result before accepting another login", async () => {
  let finish!: (result: NativeLoginResult) => void;
  const signIn = vi.fn(() => new Promise<NativeLoginResult>(resolve => { finish = resolve; }));
  const { nativeClear, access } = setup("/login", undefined, signIn);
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

it.each([["이메일 회원가입", "signup"], ["비밀번호 재설정", "reset"]] as const)(
  "offers %s through Cognito without a local session", async (label, intent) => {
    const { begin, redirect } = setup("/login");
    fireEvent.click(screen.getByRole("button", { name: label }));
    await waitFor(() => expect(begin).toHaveBeenCalledWith(intent));
    expect(redirect).toHaveBeenCalledTimes(1);
    expect(screen.getByLabelText("session state")).not.toHaveTextContent(/^AUTHENTICATED$/);
  },
);

it("completes the callback and signs out without rendering the access token", async () => {
  const { complete, clear, redirect, logoutUrl } = setup("/auth/callback");
  expect(await screen.findByRole("button", { name: "로그아웃" })).toBeInTheDocument();
  expect(complete).toHaveBeenCalledTimes(1);
  expect(screen.queryByText("private-token")).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "로그아웃" }));
  expect(clear).toHaveBeenCalledTimes(1);
  expect(redirect).toHaveBeenCalledWith(logoutUrl);
  expect(screen.getByLabelText("session state")).toHaveTextContent("ANONYMOUS");
});

it("mounts protected UI for an authenticated Cognito session", async () => {
  setup("/auth/callback");
  fireEvent.click(await screen.findByRole("link", { name: "상품 등록하기" }));
  expect(screen.getByText("보호된 등록 폼")).toBeInTheDocument();
});

it("ignores a delayed 401 from an older session but expires the current session on 401", async () => {
  const { access } = setup("/auth/callback");
  await screen.findByRole("button", { name: "로그아웃" });
  const oldAccess = access();
  let finish!: (response: Response) => void;
  const oldClient = createProtectedApiClient("https://api.example.test",
    () => new Promise(resolve => { finish = resolve; }), oldAccess);
  const oldRequest = oldClient.get("/api/v1/me").catch(error => error);
  fireEvent.click(screen.getByText("다시 인증"));
  await waitFor(() => expect(access()).not.toBe(oldAccess));
  await waitFor(() => expect(access()?.token()).toBe("private-token"));
  expect(oldAccess.token()).toBeUndefined();
  await act(async () => { finish(new Response(null, { status: 401 })); await oldRequest; });
  expect(screen.getByLabelText("session state")).toHaveTextContent("AUTHENTICATED");
  const currentClient = createProtectedApiClient("https://api.example.test",
    async () => new Response(null, { status: 401 }), access());
  await act(async () => {
    await expect(currentClient.get("/api/v1/me")).rejects.toMatchObject({ status: 401 });
  });
  expect(screen.getByLabelText("session state")).toHaveTextContent("EXPIRED");
});

it("shows a safe login error when the callback is rejected", async () => {
  setup("/auth/callback", vi.fn(async () => { throw Error("private detail"); }));
  expect(await screen.findByRole("alert")).toHaveTextContent("로그인에 실패했습니다.");
  expect(screen.queryByText("private detail")).not.toBeInTheDocument();
});

it("shows callback progress, then offers native sign-in again when the session is expired", async () => {
  let finish!: (session: { accessToken: string; expiresAt: number }) => void;
  const { nativeSignIn } = setup("/auth/callback", vi.fn(() => new Promise(resolve => { finish = resolve; })));
  expect(screen.getByRole("heading", { name: "로그인 확인 중" })).toBeVisible();
  expect(screen.getByText("로그인을 확인하고 있습니다.")).toHaveAttribute("role", "status");
  await act(async () => finish({ accessToken: "expired-token", expiresAt: Date.now() - 1 }));
  expect(await screen.findByRole("alert")).toHaveTextContent("세션이 만료되었습니다.");
  expect(screen.queryByText("expired-token")).not.toBeInTheDocument();
  await act(async () => submitLogin());
  expect(nativeSignIn).toHaveBeenCalledTimes(1);
});

it("does not restore a session if a callback resolves after sign-out", async () => {
  let finish!: (session: { accessToken: string; expiresAt: number }) => void;
  setup("/auth/callback", vi.fn(() => new Promise(resolve => { finish = resolve; })));
  fireEvent.click(screen.getByText("세션 지우기"));
  await act(async () => finish({ accessToken: "private-token", expiresAt: Date.now() + 60000 }));
  expect(screen.getByLabelText("session state")).toHaveTextContent("ANONYMOUS");
  expect(screen.queryByRole("button", { name: "로그아웃" })).not.toBeInTheDocument();
});

it("clears a Cognito session when its timer expires", async () => {
  vi.useFakeTimers();
  try {
    setup("/auth/callback", vi.fn(async () => ({ accessToken: "test", expiresAt: Date.now() + 500 })));
    await act(async () => {});
    expect(screen.getByLabelText("session state")).toHaveTextContent("AUTHENTICATED");
    await act(async () => { await vi.advanceTimersByTimeAsync(500); });
    expect(screen.getByLabelText("session state")).toHaveTextContent("EXPIRED");
  } finally { vi.useRealTimers(); }
});
