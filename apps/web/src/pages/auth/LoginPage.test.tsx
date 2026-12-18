import { cleanup, render, screen } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, expect, it, vi } from "vitest";
import { AuthProvider } from "../../features/auth/auth-context";
import { LoginPage } from "./LoginPage";
import { RequireAuthenticated } from "./RequireAuthenticated";

afterEach(cleanup);

it("requires managed authentication before entering the registration form", async () => {
  const cognito = {
    flow: { begin: vi.fn(async () => "https://login.example.test/authorize"), complete: vi.fn(), clear: vi.fn() },
    logoutUrl: "https://login.example.test/logout", redirect: vi.fn(),
  };
  render(<MemoryRouter initialEntries={["/listings/new"]}><AuthProvider cognito={cognito}><Routes>
    <Route path="/login" element={<LoginPage />} />
    <Route element={<RequireAuthenticated />}>
      <Route path="/listings/new" element={<p>보호된 등록 폼</p>} />
    </Route>
  </Routes></AuthProvider></MemoryRouter>);
  expect(await screen.findByText("상품을 등록하려면 먼저 로그인해 주세요.")).toBeVisible();
  expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
  expect(screen.queryByText("보호된 등록 폼")).not.toBeInTheDocument();
  expect(screen.getByRole("button", { name: "로그인 계속하기" })).toBeVisible();
  expect(screen.getByRole("button", { name: "이메일 회원가입" })).toBeVisible();
});
