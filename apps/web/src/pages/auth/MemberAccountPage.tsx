import { useEffect, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { joinApiUrl, protectApiRequest } from "../../shared/api/api-client";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { StatusMessage } from "../../shared/ui/Feedback";

type Profile = Readonly<{ nickname: string; version: number }>;
type View = { mode: "loading" | "unavailable" } | { mode: "ready"; profile: Profile | null };

function message(code: string): string {
  switch (code) {
    case "INVALID_NICKNAME": return "닉네임을 2~30자로 입력하세요.";
    case "ACTIVE_AUCTION_OBLIGATIONS": return "진행 중인 판매 경매나 입찰이 끝난 뒤 다시 탈퇴를 신청하세요.";
    case "WITHDRAWAL_UNAVAILABLE": return "현재 이 환경에서는 회원 탈퇴를 신청할 수 없습니다.";
    case "ACCOUNT_INACTIVE": return "탈퇴 중이거나 탈퇴가 완료된 계정입니다.";
    default: return "요청을 처리하지 못했습니다. 잠시 뒤 다시 시도하세요.";
  }
}

async function errorCode(response: Response) {
  const result: { code?: string } | null = await response.json().catch(() => null);
  return result?.code ?? "";
}

export function MemberAccountPage({ apiBaseUrl }: { apiBaseUrl: string }) {
  const { cognitoAccess, signOut } = useAuth();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const returnTo = searchParams.get("returnTo") ?? "";
  const canReturn = returnTo === "/listings/new" || /^\/auctions\/[\w-]+$/.test(returnTo);
  const [view, setView] = useState<View>({ mode: "loading" });
  const [nickname, setNickname] = useState("");
  const [feedback, setFeedback] = useState<{ text: string; error: boolean }>();
  const [busy, setBusy] = useState(false);
  const [confirmWithdrawal, setConfirmWithdrawal] = useState(false);
  const [revision, reload] = useState(0);
  const profilePath = "/api/v1/me/profile";

  function request(path: string, method: string, body?: object, signal?: AbortSignal) {
    if (!cognitoAccess) return Promise.reject(new Error("Authentication required"));
    const send = protectApiRequest(apiBaseUrl, fetch, cognitoAccess);
    return send(joinApiUrl(apiBaseUrl, path), {
      method, signal,
      headers: {
        Accept: "application/json",
        ...(body ? { "Content-Type": "application/json" } : {}),
      },
      ...(body ? { body: JSON.stringify(body) } : {}),
    });
  }

  useEffect(() => {
    const controller = new AbortController();
    setView({ mode: "loading" });
    void (async () => {
      try {
        const response = await request(profilePath, "GET", undefined, controller.signal);
        if (response.status !== 404 && !response.ok) {
          const code = await errorCode(response);
          if (!controller.signal.aborted) {
            setFeedback({ text: message(code), error: true });
            setView({ mode: "unavailable" });
          }
          return;
        }
        const profile = response.status === 404 ? null : await response.json() as Profile;
        if (!controller.signal.aborted) {
          setNickname(profile?.nickname ?? "");
          setView({ mode: "ready", profile });
        }
      } catch {
        if (!controller.signal.aborted) {
          setFeedback({ text: message(""), error: true });
          setView({ mode: "unavailable" });
        }
      }
    })();
    return () => controller.abort();
  }, [apiBaseUrl, cognitoAccess, revision]);

  async function save(profile: Profile | null) {
    setBusy(true);
    setFeedback(undefined);
    try {
      const body = profile ? { nickname, version: profile.version } : { nickname };
      const response = await request(profilePath, profile ? "PATCH" : "POST", body);
      if (response.status === 409) {
        setFeedback({ text: "다른 곳에서 프로필이 변경되어 최신 정보를 다시 불러왔습니다.", error: true });
        reload(revision + 1);
      } else if (response.ok) {
        const next = await response.json() as Profile;
        setNickname(next.nickname);
        setView({ mode: "ready", profile: next });
        if (!profile && canReturn) {
          navigate(returnTo, { replace: true });
        } else {
          setFeedback({ text: "프로필을 저장했습니다.", error: false });
        }
      } else setFeedback({ text: message(await errorCode(response)), error: true });
    } catch {
      setFeedback({ text: message(""), error: true });
    } finally {
      setBusy(false);
    }
  }

  async function withdraw() {
    setBusy(true);
    setFeedback(undefined);
    try {
      const response = await request("/api/v1/me/withdrawal", "POST");
      if (response.ok) signOut();
      else setFeedback({ text: message(await errorCode(response)), error: true });
    } catch {
      setFeedback({ text: message(""), error: true });
    } finally {
      setBusy(false);
    }
  }

  return <section className="member-settings" aria-labelledby="member-settings-title">
    <h2 id="member-settings-title">계정 설정</h2>
    {view.mode === "loading" && <StatusMessage kind="loading">프로필을 불러오는 중입니다.</StatusMessage>}
    {feedback && <StatusMessage kind={feedback.error ? "error" : "success"}>{feedback.text}</StatusMessage>}
    {view.mode === "unavailable" && <Button variant="secondary" onClick={() => {
      setFeedback(undefined);
      reload(revision + 1);
    }}>다시 조회</Button>}
    {view.mode === "ready" && <>
      <section className="member-card" aria-labelledby="member-profile-title">
        <h3 id="member-profile-title">프로필</h3>
        {!view.profile && <p>입찰과 상품 등록에 사용할 닉네임을 등록하세요.</p>}
        <form className="member-settings__form" onSubmit={(event) => { event.preventDefault(); void save(view.profile); }}>
          <Field id="member-nickname" label="닉네임" description="2~30자로 입력하세요.">
            {control => <input {...control} value={nickname} required disabled={busy}
              onChange={(event) => setNickname(event.target.value)} />}
          </Field>
          <Button type="submit" pendingLabel={busy ? "처리 중" : undefined}>
            {view.profile ? "변경 저장" : "프로필 등록"}
          </Button>
        </form>
      </section>
      {view.profile && <section className="member-card" aria-labelledby="member-withdrawal">
        <h3 id="member-withdrawal">계정 탈퇴</h3>
        {confirmWithdrawal ? <>
          <p>닉네임은 삭제되고 기존 경매와 입찰 이력은 보존됩니다. 탈퇴를 신청하시겠어요?</p>
          <div className="member-card__actions">
            <Button disabled={busy} onClick={() => void withdraw()}>탈퇴 신청</Button>
            <Button variant="ghost" disabled={busy} onClick={() => setConfirmWithdrawal(false)}>취소</Button>
          </div>
        </> : <Button variant="secondary" disabled={busy} onClick={() => setConfirmWithdrawal(true)}>탈퇴 조건 확인</Button>}
      </section>}
    </>}
  </section>;
}
