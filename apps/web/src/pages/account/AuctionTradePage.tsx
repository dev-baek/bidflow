import { useEffect, useMemo, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import { Button } from "../../shared/ui/Button";
import { Badge, StatusMessage, type FeedbackTone } from "../../shared/ui/Feedback";

type Status = "AWAITING_BOTH" | "AWAITING_YOU" | "AWAITING_OTHER" | "COMPLETED";
type Trade = {
  auctionId: string; title: string; finalPrice: number; soldAt: string; role: "SELLER" | "BUYER";
  status: Status; sellerConfirmedAt: string | null; buyerConfirmedAt: string | null; completedAt: string | null;
};
type View = { status: "loading" | "unavailable" | "error" } | { status: "ready"; trade: Trade };

const states: Record<Status, { label: string; tone: FeedbackTone }> = {
  AWAITING_BOTH: { label: "양쪽 확인 대기", tone: "neutral" },
  AWAITING_YOU: { label: "내 확인 필요", tone: "info" },
  AWAITING_OTHER: { label: "상대 확인 대기", tone: "warning" },
  COMPLETED: { label: "거래 완료", tone: "success" },
};
const date = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", dateStyle: "medium", timeStyle: "short", hourCycle: "h23",
});

export function AuctionTradePage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  const { auctionId } = useParams();
  const { cognitoAccess } = useAuth();
  return auctionId && cognitoAccess && <TradePanel key={cognitoAccess.id + ":" + auctionId}
    apiBaseUrl={apiBaseUrl} access={cognitoAccess} auctionId={auctionId} />;
}

function TradePanel({ apiBaseUrl, access, auctionId }: Readonly<{
  apiBaseUrl: string; access: AccessTokenSource; auctionId: string;
}>) {
  const send = useMemo(() => protectApiRequest(apiBaseUrl, fetch, access), [apiBaseUrl, access]);
  const endpoint = joinApiUrl(apiBaseUrl, "/api/v1/me/auctions/" + encodeURIComponent(auctionId) + "/trade");
  const [view, setView] = useState<View>({ status: "loading" });
  const [revision, setRevision] = useState(0);
  const [confirming, setConfirming] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string>();

  useEffect(() => {
    const abort = new AbortController();
    void (async () => {
      try {
        const response = await send(endpoint, { signal: abort.signal });
        if (response.status === 404 || response.status === 400) {
          if (!abort.signal.aborted) setView({ status: "unavailable" });
          return;
        }
        if (!response.ok) throw new Error("trade request failed");
        const trade: Trade = await response.json();
        if (!abort.signal.aborted) setView({ status: "ready", trade });
      } catch {
        if (!abort.signal.aborted) setView({ status: "error" });
      }
    })();
    return () => abort.abort();
  }, [endpoint, revision, send]);

  function reload() {
    setSaveError(undefined);
    setConfirming(false);
    setView({ status: "loading" });
    setRevision(value => value + 1);
  }

  async function confirm() {
    if (saving || !confirming) return;
    setSaving(true);
    setSaveError(undefined);
    try {
      const response = await send(endpoint + "/confirmation", { method: "PATCH" });
      if (response.status === 403) {
        setSaveError("계정 상태를 확인하거나 프로필을 등록한 뒤 다시 시도해 주세요.");
        return;
      }
      if (!response.ok) throw new Error("trade confirmation failed");
      const trade: Trade = await response.json();
      setView({ status: "ready", trade });
      setConfirming(false);
    } catch {
      setSaveError("거래 확인을 저장하지 못했습니다. 다시 시도해 주세요.");
    } finally {
      setSaving(false);
    }
  }

  const trade = view.status === "ready" ? view.trade : undefined;
  const seller = trade?.role === "SELLER";
  const state = trade ? states[trade.status] : undefined;

  return <section className="auction-history auction-trade" aria-labelledby="auction-trade-title">
    <div className="auction-history__heading-actions">
      <h2 id="auction-trade-title">거래 확인</h2>
      {view.status === "ready" && <Button variant="secondary" onClick={reload} disabled={saving}>상태 새로고침</Button>}
    </div>
    {view.status === "loading" && <StatusMessage kind="loading">거래 정보를 불러오는 중입니다.</StatusMessage>}
    {view.status === "unavailable" && <StatusMessage kind="empty">확인할 수 있는 거래가 없습니다.</StatusMessage>}
    {view.status === "error" && <>
      <StatusMessage kind="error">거래 정보를 불러오지 못했습니다.</StatusMessage>
      <Button variant="secondary" onClick={reload}>다시 시도</Button>
    </>}
    {trade && state && <>
      <div className="auction-trade__summary">
        <div role="status"><Badge tone={state.tone}>{state.label}</Badge></div>
        <h3>{trade.title}</h3>
        <dl>
          <div><dt>확정 낙찰가</dt><dd><strong>{trade.finalPrice.toLocaleString("ko-KR")}원</strong></dd></div>
          <div><dt>낙찰 확정</dt><dd><TradeTime value={trade.soldAt} /></dd></div>
          {trade.completedAt && <div><dt>거래 완료 시각</dt><dd><TradeTime value={trade.completedAt} /></dd></div>}
        </dl>
      </div>
      <dl className="auction-trade__parties" aria-label="당사자 확인 상태">
        <Party label={seller ? "판매자 (나)" : "판매자"} at={trade.sellerConfirmedAt} />
        <Party label={seller ? "낙찰자" : "낙찰자 (나)"} at={trade.buyerConfirmedAt} />
      </dl>
      {confirming && <StatusMessage kind="warning">거래 사실을 확인했나요? 제출한 확인은 취소할 수 없습니다.</StatusMessage>}
      {saveError && <StatusMessage kind="error">{saveError}</StatusMessage>}
      <div className="seller-auction__actions">
        <Link className="ui-button ui-button--secondary" to={`/auctions/${encodeURIComponent(trade.auctionId)}`}>경매 상세 보기</Link>
        {confirming
          ? <><Button variant="secondary" disabled={saving} onClick={() => {
            setConfirming(false);
            setSaveError(undefined);
          }}>돌아가기</Button>
            <Button pendingLabel={saving ? "저장 중…" : undefined} onClick={() => void confirm()}>내 확인 제출</Button></>
          : !(seller ? trade.sellerConfirmedAt : trade.buyerConfirmedAt) &&
            <Button onClick={() => setConfirming(true)}>거래 확인하기</Button>}
      </div>
      <Link className="auction-trade__back" to={seller ? "/me/sales?state=SOLD" : "/me/bids?state=WON"}>
        {seller ? "내 판매로 돌아가기" : "낙찰 내역으로 돌아가기"}
      </Link>
    </>}
  </section>;
}

function Party({ label, at }: Readonly<{ label: string; at: string | null }>) {
  return <div><dt>{label}</dt><dd>
    <Badge tone={at ? "success" : "neutral"}>{at ? "확인함" : "확인 대기"}</Badge>
    {at && <TradeTime value={at} />}
  </dd></div>;
}

function TradeTime({ value }: Readonly<{ value: string }>) {
  return <time dateTime={value}>{date.format(new Date(value))} KST</time>;
}
