import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, expect, it, vi } from "vitest";
import { AuthProvider } from "../../features/auth/auth-context";
import { LoginPage, validateLogin } from "./LoginPage";
import { RequireAuthenticated } from "./RequireAuthenticated";

afterEach(cleanup);

it.each([
  ["", "", { email: "이메일 주소를 확인하세요.", password: "비밀번호를 입력하세요." }],
  ["member@", "password", { email: "이메일 주소를 확인하세요.", password: undefined }],
  [" member@example.test ", "  pass  ", { email: undefined, password: undefined }],
])("validates the submitted email and password without modifying the password (%s)", (email, password, expected) => {
  expect(validateLogin(email, password)).toEqual(expected);
});

it("requires authentication and validates accessible login fields before submitting", async () => {
  const cognito = {
    flow: { begin: vi.fn(async () => "https://login.example.test/authorize"), complete: vi.fn(), clear: vi.fn() },
    logoutUrl: "https://login.example.test/logout", redirect: vi.fn(), native: { signIn: vi.fn(), clear: vi.fn() },
  };
  render(<MemoryRouter initialEntries={["/listings/new"]}><AuthProvider cognito={cognito}><Routes>
    <Route path="/login" element={<LoginPage />} />
    <Route element={<RequireAuthenticated />}>
      <Route path="/listings/new" element={<p>보호된 등록 폼</p>} />
    </Route>
  </Routes></AuthProvider></MemoryRouter>);
  expect(await screen.findByText("상품을 등록하려면 먼저 로그인해 주세요.")).toBeVisible();
  expect(screen.getByLabelText("이메일")).toHaveAttribute("autocomplete", "email");
  expect(screen.getByLabelText("비밀번호")).toHaveAttribute("autocomplete", "current-password");
  expect(screen.queryByText("보호된 등록 폼")).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "로그인" }));
  expect(screen.getByLabelText("이메일")).toHaveFocus();
  expect(screen.getByLabelText("이메일")).toHaveAttribute("aria-invalid", "true");
  expect(cognito.native.signIn).not.toHaveBeenCalled();
  expect(screen.getByRole("button", { name: "이메일 회원가입" })).toBeVisible();
});
