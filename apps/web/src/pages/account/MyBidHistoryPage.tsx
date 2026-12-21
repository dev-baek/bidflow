import { useEffect, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { joinApiUrl, protectApiRequest } from "../../shared/api/api-client";
import { AuctionPhoto } from "../../shared/ui/AuctionPhoto";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { Badge, StatusMessage } from "../../shared/ui/Feedback";

import { bidHistoryStates as states, type BidEntry, type BidHistoryPage, type BidHistoryState as Filter } from "./bid-history";

type View = BidHistoryPage & { status: "loading" | "ready" | "error" };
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
    <header className="my-bids__heading">
      <h2 id="my-bids-title">{filter === "WON" ? "낙찰 내역" : "내 입찰"}</h2>
      <Field id="my-bids-state" label="경매 상태">
        {control => <select {...control} value={filter} onChange={event => {
          setParams(event.target.value ? { state: event.target.value } : {});
        }}>
          <option value="">전체</option>
          {Object.entries(states).map(([value, { label }]) => <option key={value} value={value}>{label}</option>)}
        </select>}
      </Field>
    </header>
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
        const page: BidHistoryPage = await response.json();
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
    {view.items.length > 0 && <>
      <p className="my-bids__count">표시 중 {view.items.length}건</p>
      <ul className="my-bids__list" aria-label="입찰한 경매">
        {view.items.map(item => <BidHistoryRow key={item.auctionId} item={item} apiBaseUrl={apiBaseUrl} />)}
      </ul>
    </>}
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


function BidHistoryRow({ item, apiBaseUrl }: Readonly<{ item: BidEntry; apiBaseUrl: string }>) {
  const path = "/auctions/" + encodeURIComponent(item.auctionId);
  const thumbnail = item.hasThumbnail ? joinApiUrl(apiBaseUrl, "/api/v1" + path + "/images/thumbnail") : undefined;
  const status = states[item.state];
  return <li className="my-bids__item">
    <AuctionPhoto src={thumbnail} alt="" />
    <div className="my-bids__summary">
      <Badge tone={status.tone}>{status.label}</Badge>
      <h3><Link to={path}>{item.title}</Link></h3>
      <p className="my-bids__price">
        <span>{item.finalPrice === null ? "현재가" : "확정 낙찰가"}</span>
        <strong>{won.format(item.finalPrice ?? item.currentPrice)}원</strong>
      </p>
      <dl className="my-bids__facts">
        <div>
          <dt>{item.lastBidKind === "AUTO_MAX" ? "마지막 제출 최대가" : "내 최근 입찰가"}</dt>
          <dd>{won.format(item.lastSubmittedAmount)}원</dd>
        </div>
        <div>
          <dt>마감 시각</dt>
          <dd><time dateTime={item.endsAt}>{deadline.format(new Date(item.endsAt))} KST</time></dd>
        </div>
      </dl>
    </div>
    <Link className="ui-button ui-button--secondary my-bids__detail" to={path}
      aria-label={item.title + " 상세 보기"}>상세 보기</Link>
  </li>;
}
