import { Navigate, useLocation } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { Button } from "../../shared/ui/Button";
import { StatusMessage } from "../../shared/ui/Feedback";
import { AuthLayout } from "./AuthLayout";

export function LoginPage() {
  const { state, signInCognito } = useAuth();
  const location = useLocation();

  if (state.mode === "AUTHENTICATED") return <Navigate to="/" replace />;

  const pending = state.mode === "AUTHENTICATING";
  return <AuthLayout title="로그인">
    <p className="auth-panel__intro">입찰하거나 상품을 등록하려면 로그인하세요.</p>
    {location.state?.from === "/listings/new" && state.mode !== "EXPIRED" &&
      <StatusMessage kind="warning">상품을 등록하려면 먼저 로그인해 주세요.</StatusMessage>}
    {state.mode === "EXPIRED" &&
      <StatusMessage kind="error">세션이 만료되었습니다. 다시 로그인하세요.</StatusMessage>}

    {state.mode === "FAILED" && <StatusMessage kind="error">{state.message}</StatusMessage>}
    {pending && <StatusMessage kind="loading">로그인 화면으로 이동하고 있습니다.</StatusMessage>}
    <Button size="lg" pendingLabel={pending ? "연결 중" : undefined} onClick={() => void signInCognito()}>
      로그인 계속하기
    </Button>
    <Button size="lg" variant="secondary" disabled={pending} onClick={() => void signInCognito("signup")}>
      이메일 회원가입
    </Button>
    <Button variant="ghost" disabled={pending} onClick={() => void signInCognito("reset")}>
      비밀번호 재설정
    </Button>
  </AuthLayout>;
}
