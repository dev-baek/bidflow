import { useEffect, useMemo, useState, type ReactNode } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import { joinApiUrl, protectApiRequest } from "../../shared/api/api-client";
import { AuctionPhoto } from "../../shared/ui/AuctionPhoto";
import { Button } from "../../shared/ui/Button";
import { Field } from "../../shared/ui/Field";
import { Badge, StatusMessage, type FeedbackTone } from "../../shared/ui/Feedback";

export type AuctionHistoryItem = {
  auctionId: string;
  title: string;
  hasThumbnail: boolean;
  state: string;
  currentPrice: number;
  finalPrice: number | null;
  endsAt: string;
};

type Page<Item> = { items: Item[]; nextCursor: string | null };
type View<Item> = Page<Item> & { status: "loading" | "ready" | "error" };
const empty: View<never> = { status: "loading", items: [], nextCursor: null };
type HistoryStatus = Readonly<{ label: string; tone: FeedbackTone }>;
type Statuses = Readonly<Record<string, HistoryStatus>>;
const unknownStatus: HistoryStatus = { label: "상태 확인 불가", tone: "neutral" };

type HistoryProps<Item> = Readonly<{
  apiBaseUrl: string;
  endpoint: string;
  statuses: Statuses;
  title: (filter: string) => string;
  label: string;
  emptyMessage: string;
  action?: ReactNode;
  emptyAction?: ReactNode;
  rowAction?: (item: Item, onRemoved: () => void) => ReactNode;
  privateAmount?: (item: Item) => { label: string; amount: number };
}>;

const deadline = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", dateStyle: "medium", timeStyle: "short", hourCycle: "h23",
});
const won = new Intl.NumberFormat("ko-KR");

export function AuctionHistoryPage<Item extends AuctionHistoryItem>(props: HistoryProps<Item>) {
  const { cognitoAccess } = useAuth();
  const [params, setParams] = useSearchParams();
  const requested = params.get("state");
  const filter = requested && Object.hasOwn(props.statuses, requested) ? requested : "";

  return <section className="auction-history" aria-labelledby="auction-history-title">
    <header className="auction-history__heading">
      <div className="auction-history__heading-actions">
        <h2 id="auction-history-title">{props.title(filter)}</h2>
        {props.action}
      </div>
      <Field id="auction-history-state" label="경매 상태">
        {control => <select {...control} value={filter} onChange={event => {
          setParams(event.target.value ? { state: event.target.value } : {});
        }}>
          <option value="">전체</option>
          {Object.entries(props.statuses).map(([value, { label }]) => <option key={value} value={value}>{label}</option>)}
        </select>}
      </Field>
    </header>
    {cognitoAccess && <HistoryList key={cognitoAccess.id + ":" + filter} {...props} filter={filter} access={cognitoAccess} />}
  </section>;
}

function HistoryList<Item extends AuctionHistoryItem>({
  filter, apiBaseUrl, access, endpoint, statuses, label, emptyMessage, emptyAction, privateAmount, rowAction,
}: HistoryProps<Item> & {
  filter: string;
  access: NonNullable<ReturnType<typeof useAuth>["cognitoAccess"]>;
}) {
  const [view, setView] = useState<View<Item>>(empty);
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
        const response = await send(joinApiUrl(apiBaseUrl, endpoint + suffix), {
          signal: controller.signal, headers: { Accept: "application/json" },
        });
        if (!response.ok) throw new Error("Auction history request failed");
        const page: Page<Item> = await response.json();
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
  }, [apiBaseUrl, endpoint, filter, query, send]);

  return <>
    {view.items.length > 0 && <>
      <p className="auction-history__count">표시 중 {view.items.length}건</p>
      <ul className="auction-history__list" aria-label={label}>
        {view.items.map(item => <AuctionHistoryRow key={item.auctionId} item={item} apiBaseUrl={apiBaseUrl}
          status={Object.hasOwn(statuses, item.state) ? statuses[item.state] ?? unknownStatus : unknownStatus}
          privateAmount={privateAmount?.(item)}
          action={rowAction?.(item, () => setView(previous => ({
            ...previous, items: previous.items.filter(row => row.auctionId !== item.auctionId),
          })))} />)}
      </ul>
    </>}
    {view.status === "loading" && <StatusMessage kind="loading">{`${label} 목록을 불러오는 중입니다.`}</StatusMessage>}
    {view.status === "error" && <>
      <StatusMessage kind="error">{`${label} 목록을 불러오지 못했습니다.`}</StatusMessage>
      <Button variant="secondary" onClick={() => setQuery({ cursor: query.cursor })}>다시 시도</Button>
    </>}
    {view.status === "ready" && <>
      {view.items.length === 0 && !view.nextCursor && <>
        <StatusMessage kind="empty">{filter ? "이 상태에 해당하는 경매가 없습니다." : emptyMessage}</StatusMessage>
        {!filter && emptyAction}
      </>}
      {(view.items.length > 0 || view.nextCursor) && <div className="auction-history__actions">
        {view.nextCursor && <Button variant="secondary" onClick={() => setQuery({ cursor: view.nextCursor })}>더 보기</Button>}
        <Button variant="ghost" onClick={() => setQuery({ cursor: null })}>현재 상태 확인</Button>
      </div>}
    </>}
  </>;
}

function AuctionHistoryRow({ item, apiBaseUrl, status, privateAmount, action }: Readonly<{
  item: AuctionHistoryItem;
  apiBaseUrl: string;
  status: HistoryStatus;
  action?: ReactNode;
  privateAmount?: { label: string; amount: number };
}>) {
  const path = "/auctions/" + encodeURIComponent(item.auctionId);
  const thumbnail = item.hasThumbnail ? joinApiUrl(apiBaseUrl, "/api/v1" + path + "/images/thumbnail") : undefined;
  return <li className="auction-history__item">
    <AuctionPhoto src={thumbnail} alt="" />
    <div className="auction-history__summary">
      <Badge tone={status.tone}>{status.label}</Badge>
      <h3><Link to={path}>{item.title}</Link></h3>
      <p className="auction-history__price">
        <span>{item.finalPrice === null ? "현재가" : "확정 낙찰가"}</span>
        <strong>{won.format(item.finalPrice ?? item.currentPrice)}원</strong>
      </p>
      <dl className="auction-history__facts">
        {privateAmount && <div>
          <dt>{privateAmount.label}</dt>
          <dd>{won.format(privateAmount.amount)}원</dd>
        </div>}
        <div>
          <dt>마감 시각</dt>
          <dd><time dateTime={item.endsAt}>{deadline.format(new Date(item.endsAt))} KST</time></dd>
        </div>
      </dl>
    </div>
    <div className="auction-history__detail">
      {action}
      <Link className="ui-button ui-button--secondary" to={path}
        aria-label={item.title + " 상세 보기"}>상세 보기</Link>
    </div>
  </li>;
}
