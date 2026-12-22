import { useEffect, useMemo, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { tradeDate, tradeStatuses, type Trade } from "../../features/auction-trade/trade";
import { useAuth } from "../../features/auth/auth-context";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import { AuctionPhoto } from "../../shared/ui/AuctionPhoto";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { Badge, StatusMessage } from "../../shared/ui/Feedback";

type Page = { items: Trade[]; nextCursor: string | null };
type View = Page & { status: "loading" | "ready" | "error" };
const empty: View = { items: [], nextCursor: null, status: "loading" };

export function AuctionTradeHistoryPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  const { cognitoAccess } = useAuth();
  const [params, setParams] = useSearchParams();
  const requestedRole = params.get("role");
  const requestedState = params.get("state");
  const role = requestedRole === "SELLER" || requestedRole === "BUYER" ? requestedRole : "";
  const state = requestedState === "PENDING" || requestedState === "COMPLETED" ? requestedState : "";
  const query = new URLSearchParams();
  if (role) query.set("role", role);
  if (state) query.set("state", state);
  const filters = query.toString();

  function filter(key: "role" | "state", value: string) {
    const updated = new URLSearchParams(filters);
    if (value) updated.set(key, value);
    else updated.delete(key);
    setParams(updated);
  }

  return <section className="auction-history" aria-labelledby="trade-history-title">
    <header className="auction-history__heading">
      <h2 id="trade-history-title">거래 내역</h2>
      <div className="trade-history__filters">
        <Field id="trade-history-role" label="거래 유형">
          {control => <select {...control} value={role} onChange={event => filter("role", event.target.value)}>
            <option value="">전체</option><option value="SELLER">판매</option><option value="BUYER">구매</option>
          </select>}
        </Field>
        <Field id="trade-history-state" label="거래 상태">
          {control => <select {...control} value={state} onChange={event => filter("state", event.target.value)}>
            <option value="">전체</option><option value="PENDING">확인 진행 중</option><option value="COMPLETED">거래 완료</option>
          </select>}
        </Field>
      </div>
    </header>
    {cognitoAccess && <History key={cognitoAccess.id + ":" + filters}
      access={cognitoAccess} apiBaseUrl={apiBaseUrl} filters={filters} />}
  </section>;
}

function History({ access, apiBaseUrl, filters }: Readonly<{
  access: AccessTokenSource; apiBaseUrl: string; filters: string;
}>) {
  const send = useMemo(() => protectApiRequest(apiBaseUrl, fetch, access), [apiBaseUrl, access]);
  const [view, setView] = useState<View>(empty);
  const [query, setQuery] = useState<{ cursor: string | null }>({ cursor: null });

  useEffect(() => {
    const abort = new AbortController();
    const params = new URLSearchParams(filters);
    if (query.cursor) params.set("cursor", query.cursor);
    setView(previous => query.cursor ? { ...previous, status: "loading" } : empty);
    void (async () => {
      try {
        const endpoint = "/api/v1/me/trades" + (params.size ? "?" + params.toString() : "");
        const response = await send(joinApiUrl(apiBaseUrl, endpoint), { signal: abort.signal });
        if (!response.ok) throw new Error("Trade history request failed");
        const page: Page = await response.json();
        if (!abort.signal.aborted) setView(previous => ({
          status: "ready", nextCursor: page.nextCursor,
          items: query.cursor ? [...previous.items, ...page.items] : page.items,
        }));
      } catch {
        if (!abort.signal.aborted) setView(previous => ({ ...previous, status: "error" }));
      }
    })();
    return () => abort.abort();
  }, [apiBaseUrl, filters, query, send]);

  return <>
    {view.items.length > 0 && <ul className="auction-history__list" aria-label="거래 내역 목록">
      {view.items.map(item => {
        const id = encodeURIComponent(item.auctionId);
        const thumbnail = item.hasThumbnail ? joinApiUrl(apiBaseUrl, `/api/v1/auctions/${id}/images/thumbnail`) : undefined;
        const status = tradeStatuses[item.status];
        const path = `/me/trades/${id}`;
        return <li className="auction-history__item" key={id}>
          <AuctionPhoto src={thumbnail} alt="" />
          <div className="auction-history__summary">
            <div className="trade-history__badges">
              <Badge>{item.role === "SELLER" ? "판매" : "구매"}</Badge>
              <Badge tone={status.tone}>{status.label}</Badge>
            </div>
            <h3>{item.title}</h3>
            <p className="auction-history__price"><span>확정 낙찰가</span><strong>{item.finalPrice.toLocaleString("ko-KR")}원</strong></p>
            <dl className="auction-history__facts">
              <div><dt>낙찰 확정</dt><dd><time dateTime={item.soldAt}>{tradeDate.format(new Date(item.soldAt))} KST</time></dd></div>
              {item.completedAt && <div><dt>거래 완료 시각</dt>
                <dd><time dateTime={item.completedAt}>{tradeDate.format(new Date(item.completedAt))} KST</time></dd></div>}
            </dl>
          </div>
          <div className="auction-history__detail">
            <Link className="ui-button ui-button--secondary" to={path} aria-label={item.title + " 거래 상세"}>거래 상세</Link>
          </div>
        </li>;
      })}
    </ul>}
    {view.status === "loading" && <StatusMessage kind="loading">거래 내역을 불러오는 중입니다.</StatusMessage>}
    {view.status === "error" && <>
      <StatusMessage kind="error">거래 내역을 불러오지 못했습니다.</StatusMessage>
      <Button variant="secondary" onClick={() => setQuery({ ...query })}>다시 시도</Button>
    </>}
    {view.status === "ready" && (view.items.length ? <div className="auction-history__actions">
      {view.nextCursor && <Button variant="secondary" onClick={() => setQuery({ cursor: view.nextCursor })}>더 보기</Button>}
      <Button variant="ghost" onClick={() => setQuery({ cursor: null })}>현재 상태 확인</Button>
    </div> : <StatusMessage kind="empty">{filters ? "선택한 조건에 해당하는 거래가 없습니다." : "아직 거래 내역이 없습니다."}</StatusMessage>)}
  </>;
}
