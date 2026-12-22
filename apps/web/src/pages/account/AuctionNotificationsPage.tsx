import { useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { notificationEndpoint, notificationChanged } from "../../features/notifications/NotificationLink";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import { Button } from "../../shared/ui/Button";
import { Badge, StatusMessage } from "../../shared/ui/Feedback";

type Item = {
  id: string; auctionId: string; title: string; kind: string;
  occurredAt: string; endsAt: string | null; readAt: string | null;
};
type Page = { items: Item[]; nextCursor: string | null };

const labels: Readonly<Record<string, string>> = {
  OUTBID: "다른 입찰자가 내 입찰가를 앞섰습니다",
  EXTENDED: "관심 경매의 마감 시각이 연장되었습니다",
  WON: "내 입찰이 낙찰되었습니다",
  LOST: "내 입찰이 패찰되었습니다",
  SOLD: "내가 등록한 경매가 낙찰되었습니다",
  UNSOLD: "내가 등록한 경매가 유찰되었습니다",
  WATCH_SOLD: "관심 경매가 낙찰로 종료되었습니다",
  TRADE_COMPLETED: "양쪽이 확인해 거래가 완료되었습니다",
  WATCH_UNSOLD: "관심 경매가 유찰로 종료되었습니다",
};
const date = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", dateStyle: "medium", timeStyle: "short", hourCycle: "h23",
});

export function AuctionNotificationsPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  const { cognitoAccess } = useAuth();
  return cognitoAccess && <Inbox key={cognitoAccess.id} apiBaseUrl={apiBaseUrl} access={cognitoAccess} />;
}

function Inbox({ apiBaseUrl, access }: Readonly<{ apiBaseUrl: string; access: AccessTokenSource }>) {
  const send = useMemo(() => protectApiRequest(apiBaseUrl, fetch, access), [apiBaseUrl, access]);
  const endpoint = joinApiUrl(apiBaseUrl, notificationEndpoint);
  const [page, setPage] = useState<Page>({ items: [], nextCursor: null });
  const [query, setQuery] = useState<{ cursor: string | null }>({ cursor: null });
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(false);
  const [reading, setReading] = useState<string | null>(null);
  const [readError, setReadError] = useState(false);

  useEffect(() => {
    const abort = new AbortController();
    setLoading(true);
    setLoadError(false);
    void (async () => {
      try {
        const suffix = query.cursor ? "?cursor=" + encodeURIComponent(query.cursor) : "";
        const response = await send(endpoint + suffix, { signal: abort.signal });
        if (!response.ok) throw new Error("inbox unavailable");
        const result: Page = await response.json();
        if (!abort.signal.aborted) setPage(previous => ({
          nextCursor: result.nextCursor,
          items: query.cursor ? [...previous.items, ...result.items] : result.items,
        }));
      } catch {
        if (!abort.signal.aborted) setLoadError(true);
      } finally {
        if (!abort.signal.aborted) setLoading(false);
      }
    })();
    return () => abort.abort();
  }, [endpoint, query, send]);

  async function mark(item: Item) {
    if (reading || item.readAt) return;
    setReading(item.id);
    setReadError(false);
    try {
      const response = await send(endpoint + "/" + encodeURIComponent(item.id) + "/read", { method: "PATCH" });
      if (!response.ok) throw new Error("mark read failed");
      const readAt = new Date().toISOString();
      setPage(previous => ({ ...previous, items: previous.items.map(row => row.id === item.id ? { ...row, readAt } : row) }));
      window.dispatchEvent(new Event(notificationChanged));
    } catch {
      setReadError(true);
    } finally {
      setReading(null);
    }
  }

  return <section className="auction-history" aria-labelledby="auction-notifications-title">
    <div className="auction-history__heading-actions">
      <h2 id="auction-notifications-title">경매 알림</h2>
      <Button variant="secondary" disabled={loading || !!reading} onClick={() => setQuery({ cursor: null })}>새로고침</Button>
    </div>
    {page.items.length > 0 && <ul className="notification-list" aria-label="경매 알림 목록">
      {page.items.map(item => <li key={item.id} className="notification-list__item" data-unread={!item.readAt}>
        <div className="notification-list__body">
          <Badge tone={item.readAt ? "neutral" : "info"}>{item.readAt ? "읽음" : "읽지 않음"}</Badge>
          <h3><Link to={`${item.kind === "TRADE_COMPLETED" ? "/me/trades" : "/auctions"}/${encodeURIComponent(item.auctionId)}`} onClick={() => void mark(item)}>{item.title}</Link></h3>
          <p>{labels[item.kind] ?? "경매 상태가 변경되었습니다"}</p>
          {item.endsAt && <p>새 마감 <time dateTime={item.endsAt}>{date.format(new Date(item.endsAt))} KST</time></p>}
          <time className="notification-list__date" dateTime={item.occurredAt}>{date.format(new Date(item.occurredAt))} KST</time>
        </div>
        {!item.readAt && <Button variant="secondary" disabled={!!reading || loading}
          onClick={() => void mark(item)} aria-label={item.title + " 알림 읽음으로 표시"}>읽음으로 표시</Button>}
      </li>)}
    </ul>}
    {loading && <StatusMessage kind="loading">경매 알림을 불러오는 중입니다.</StatusMessage>}
    {loadError && <>
      <StatusMessage kind="error">경매 알림을 불러오지 못했습니다.</StatusMessage>
      <Button variant="secondary" onClick={() => setQuery({ ...query })}>다시 시도</Button>
    </>}
    {readError && <StatusMessage kind="error">읽음 상태를 저장하지 못했습니다. 다시 시도해 주세요.</StatusMessage>}
    {!loading && !loadError && !page.items.length && <StatusMessage kind="empty">아직 받은 경매 알림이 없습니다.</StatusMessage>}
    {page.nextCursor && !loadError && <Button variant="secondary" disabled={loading || !!reading}
      onClick={() => setQuery({ cursor: page.nextCursor })}>더 보기</Button>}
  </section>;
}
