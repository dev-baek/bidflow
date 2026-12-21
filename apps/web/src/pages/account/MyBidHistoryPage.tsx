import { useEffect, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { joinApiUrl, protectApiRequest } from "../../shared/api/api-client";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { Badge, StatusMessage } from "../../shared/ui/Feedback";

const states = {
  LEADING: { label: "현재 선두", tone: "info" },
  OUTBID: { label: "추월됨", tone: "warning" },
  FINALIZING: { label: "마감 처리 중", tone: "warning" },
  WON: { label: "낙찰", tone: "success" },
  LOST: { label: "패찰", tone: "neutral" },
  UNSOLD: { label: "유찰", tone: "neutral" },
  CANCELLED: { label: "취소", tone: "neutral" },
} as const;

type Filter = keyof typeof states;
type BidEntry = {
  auctionId: string;
  title: string;
  state: Filter;
  lastBidKind: "DIRECT" | "AUTO_MAX";
  lastSubmittedAmount: number;
  currentPrice: number;
  finalPrice: number | null;
  endsAt: string;
};

type Page = { items: BidEntry[]; nextCursor: string | null };
type View = Page & { status: "loading" | "ready" | "error" };
const empty: View = { status: "loading", items: [], nextCursor: null };
const deadline = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", dateStyle: "medium", timeStyle: "short", hourCycle: "h23",
});
const won = new Intl.NumberFormat("ko-KR");

export function MyBidHistoryPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  const { cognitoAccess } = useAuth();
  const [params, setParams] = useSearchParams();
  const requested = params.get("state");
  const filter = requested && Object.hasOwn(states, requested) ? requested as Filter : "";

  return <section className="my-bids" aria-labelledby="my-bids-title">
    <h2 id="my-bids-title">내 입찰</h2>
    <Field id="my-bids-state" label="경매 상태">
      {control => <select {...control} value={filter} onChange={event => {
        setParams(event.target.value ? { state: event.target.value } : {});
      }}>
        <option value="">전체</option>
        {Object.entries(states).map(([value, { label }]) => <option key={value} value={value}>{label}</option>)}
      </select>}
    </Field>
    {cognitoAccess && <BidHistory key={cognitoAccess.id + ":" + filter} filter={filter} apiBaseUrl={apiBaseUrl} access={cognitoAccess} />}
  </section>;
}

type BidHistoryProps = {
  filter: Filter | "";
  apiBaseUrl: string;
  access: NonNullable<ReturnType<typeof useAuth>["cognitoAccess"]>;
};

function BidHistory({ filter, apiBaseUrl, access }: BidHistoryProps) {
  const [view, setView] = useState(empty);
  const [query, setQuery] = useState<{ cursor: string | null }>({ cursor: null });
  const send = useMemo(() => protectApiRequest(apiBaseUrl, fetch, access), [access, apiBaseUrl]);

  useEffect(() => {
    const controller = new AbortController();
    const params = new URLSearchParams();
    if (filter) params.set("state", filter);
    if (query.cursor) params.set("cursor", query.cursor);
    setView(previous => query.cursor ? { ...previous, status: "loading" } : empty);

    void (async () => {
      try {
        const suffix = params.size ? "?" + params.toString() : "";
        const response = await send(joinApiUrl(apiBaseUrl, "/api/v1/me/bids" + suffix), {
          signal: controller.signal, headers: { Accept: "application/json" },
        });
        if (!response.ok) throw new Error("입찰 내역 조회 실패");
        const page: Page = await response.json();
        if (controller.signal.aborted) return;
        setView(previous => ({
          status: "ready", nextCursor: page.nextCursor,
          items: query.cursor ? [...previous.items, ...page.items] : page.items,
        }));
      } catch {
        if (!controller.signal.aborted) setView(previous => ({ ...previous, status: "error" }));
      }
    })();

    return () => controller.abort();
  }, [apiBaseUrl, filter, query, send]);

  return <>
    {view.items.length > 0 && <ul className="my-bids__list" aria-label="입찰한 경매">
      {view.items.map(item => <li key={item.auctionId} className="member-card my-bids__item">
        <div className="my-bids__item-header">
          <h3><Link to={"/auctions/" + encodeURIComponent(item.auctionId)}>{item.title}</Link></h3>
          <Badge tone={states[item.state].tone}>{states[item.state].label}</Badge>
        </div>
        <dl className="my-bids__facts">
          <div>
            <dt>{item.lastBidKind === "AUTO_MAX" ? "마지막 제출 최대가" : "내 최근 입찰가"}</dt>
            <dd>{won.format(item.lastSubmittedAmount)}원</dd>
          </div>
          <div>
            <dt>{item.finalPrice === null ? "현재가" : "확정 낙찰가"}</dt>
            <dd>{won.format(item.finalPrice ?? item.currentPrice)}원</dd>
          </div>
          <div>
            <dt>마감 시각</dt>
            <dd><time dateTime={item.endsAt}>{deadline.format(new Date(item.endsAt))} KST</time></dd>
          </div>
        </dl>
      </li>)}
    </ul>}
    {view.status === "loading" && <StatusMessage kind="loading">입찰 내역을 불러오는 중입니다.</StatusMessage>}
    {view.status === "error" && <>
      <StatusMessage kind="error">입찰 내역을 불러오지 못했습니다.</StatusMessage>
      <Button variant="secondary" onClick={() => setQuery({ cursor: query.cursor })}>다시 시도</Button>
    </>}
    {view.status === "ready" && <>
      {view.items.length === 0 && <>
        <StatusMessage kind="empty">{filter ? "이 상태에 해당하는 경매가 없습니다." : "아직 승인된 입찰이 없습니다."}</StatusMessage>
        {!filter && <Link to="/listings?sort=RELEVANCE">경매 둘러보기</Link>}
      </>}
      {view.items.length > 0 && <div className="my-bids__actions">
        {view.nextCursor && <Button variant="secondary" onClick={() => setQuery({ cursor: view.nextCursor })}>더 보기</Button>}
        <Button variant="ghost" onClick={() => setQuery({ cursor: null })}>현재 상태 확인</Button>
      </div>}
    </>}
  </>;
}
