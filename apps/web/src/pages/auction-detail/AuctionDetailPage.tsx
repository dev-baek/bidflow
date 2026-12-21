import { useCallback, useEffect, useMemo, useReducer, useRef, useState } from "react";
import { ApiError, createApiClient, createProtectedApiClient, joinApiUrl, type AccessTokenSource, type ApiClient } from "../../shared/api/api-client";
import { auctionDetailReducer, createAuctionDetailState, estimatedServerTime, scheduledOpeningAt, type AuctionDetail, type AuctionTimeAnchor } from "../../features/auction-detail/auction-detail-state";
import { BidRequestForm } from "./BidRequestForm";
import { PrivateAuctionOutcome } from "./PrivateAuctionOutcome";
import { subscribeAuctionUpdates, type BidResultMessage } from "../../features/auction-realtime/auction-realtime-client";
import { Badge, StatusMessage, type FeedbackTone } from "../../shared/ui/Feedback";
import { AuctionPhoto } from "../../shared/ui/AuctionPhoto";
import { Button } from "../../shared/ui/Button";
import { PageLayout } from "../../shared/ui/PageLayout";
import { remainingTime } from "../../shared/auction-time";
import { exceedsBidCeiling } from "../../shared/won-amount";
import { WatchlistButton } from "../../features/watchlist/WatchlistButton";
import { useWatchlistStatuses } from "../../features/watchlist/watchlist";
import { searchCategories } from "../../features/listing-search/search-state";
import { conditionGrades } from "../../shared/product-condition";
import { bidReceiptSlot } from "../../features/bid-request/bid-receipt";

export type AuctionDetailPageProps = Readonly<{ auctionId: string; apiBaseUrl: string; wsBaseUrl: string; client?: ApiClient; cognitoAccess?: AccessTokenSource }>;

const auctionStatus = {
  SCHEDULED: { text: "시작 전", tone: "info" },
  ACTIVE: { text: "진행 중", tone: "success" },
  ENDED: { text: "종료", tone: "neutral" },
  CANCELLED: { text: "취소", tone: "warning" },
} satisfies Record<AuctionDetail["status"], { text: string; tone: FeedbackTone }>;

const deadlineFormat = new Intl.DateTimeFormat("ko-KR", { dateStyle: "medium", timeStyle: "short", timeZone: "UTC", hourCycle: "h23" });

export function AuctionDetailPage(props: AuctionDetailPageProps) {
  return <AuctionDetailContent key={props.auctionId} {...props} />;
}

function AuctionDetailContent({ auctionId, apiBaseUrl, wsBaseUrl, client, cognitoAccess }: AuctionDetailPageProps) {
  const [state, dispatch] = useReducer(auctionDetailReducer, undefined, createAuctionDetailState);
  const ready = state.mode === "READY";
  const markIds = useMemo(() => ready ? [auctionId] : [], [ready, auctionId]);
  const mark = useWatchlistStatuses(markIds);
  const [bidResult, setBidResult] = useState<BidResultMessage>();
  const [reconnecting, setReconnecting] = useState(false);
  const [openingObservation, setOpeningObservation] = useState<number>();
  const [observedDeadline, setObservedDeadline] = useState<string>();
  const requests = useRef<{ confirmedVersion?: number; pending?: { version?: number } }>({});
  const defaultClient = useMemo(() => createApiClient(apiBaseUrl, fetch), [apiBaseUrl]);
  const resolvedClient = client ?? defaultClient;
  const protectedClient = useMemo(() => client ?? (cognitoAccess ? createProtectedApiClient(apiBaseUrl, fetch, cognitoAccess)
    : resolvedClient), [apiBaseUrl, client, cognitoAccess, resolvedClient]);
  const credential = cognitoAccess?.token;

  const refreshSnapshot = useCallback((version?: number) => {
    const current = requests.current;
    if (version !== undefined && version <= Math.max(current.confirmedVersion ?? -1, current.pending?.version ?? -1)) return;
    // A forced refresh replaces an in-flight lookup without reopening duplicates for its version.
    const pending = { version: version ?? current.pending?.version };
    current.pending = pending;
    const finish = () => {
      if (requests.current.pending !== pending) return false;
      current.pending = undefined;
      return true;
    };
    const failed = (error?: unknown) => {
      if (!finish()) return;
      current.confirmedVersion = undefined;
      dispatch(error instanceof ApiError && error.status === 404 ? { type: "NOT_FOUND" } : { type: "LOAD_FAILED" });
    };
    resolvedClient.get<AuctionDetail>(`/api/v1/auctions/${encodeURIComponent(auctionId)}`)
      .then((detail) => {
        if (detail.auctionId !== auctionId) return failed();
        if (!finish()) return;
        if (Number.isSafeInteger(detail.auctionVersion) && detail.auctionVersion >= 0) {
          current.confirmedVersion = Math.max(current.confirmedVersion ?? -1, detail.auctionVersion);
        }
        dispatch({ type: "SNAPSHOT_LOADED", detail, receivedAt: performance.now() });
      })
      .catch(failed);
  }, [auctionId, resolvedClient]);
  const load = useCallback(() => refreshSnapshot(), [refreshSnapshot]);

  useEffect(() => {
    load();
    const refreshVisible = () => { if (document.visibilityState === "visible") load(); };
    document.addEventListener("visibilitychange", refreshVisible);
    return () => {
      requests.current = {};
      document.removeEventListener("visibilitychange", refreshVisible);
    };
  }, [load]);
  useEffect(() => {
    setReconnecting(false);
    setBidResult(undefined);
    if (credential) return subscribeAuctionUpdates(wsBaseUrl, auctionId, credential, refreshSnapshot, setBidResult, setReconnecting);
  }, [auctionId, refreshSnapshot, credential, wsBaseUrl]);

  const snapshot = state.mode === "READY" ? state.detail : undefined;
  const opensAt = snapshot ? scheduledOpeningAt(snapshot) : undefined;
  const anchor = state.mode === "READY" ? state.timeAnchor : undefined;
  const hasOpened = anchor !== undefined && opensAt !== undefined
    && estimatedServerTime(anchor, openingObservation ?? anchor.receivedAt) >= opensAt;
  useEffect(() => {
    if (hasOpened || !anchor || opensAt === undefined) return;
    const delay = Math.max(0, opensAt - estimatedServerTime(anchor, performance.now()));
    const timer = window.setTimeout(() => {
      const now = performance.now();
      setOpeningObservation(now);
      if (snapshot?.minimumBid === null && estimatedServerTime(anchor, now) >= opensAt) load();
    }, Math.min(2_147_483_647, Math.ceil(delay)));
    return () => window.clearTimeout(timer);
  }, [anchor, hasOpened, load, opensAt, openingObservation, snapshot]);

  if (state.mode !== "READY") return <PageLayout width="form">
    {state.mode === "LOADING" && <StatusMessage kind="loading">경매 정보를 불러오는 중입니다.</StatusMessage>}
    {state.mode === "NOT_FOUND" && <section className="auction-detail-message">
      <h1>경매를 찾을 수 없습니다</h1>
      <a className="ui-button ui-button--secondary ui-button--md" href="/listings">경매 목록 보기</a>
    </section>}
    {state.mode === "ERROR" && <section className="auction-detail-message">
      <StatusMessage kind="error">경매 정보를 불러오지 못했습니다.</StatusMessage>
      <Button variant="secondary" onClick={load}>다시 조회</Button>
    </section>}
  </PageLayout>;

  const { detail } = state;
  const closed = detail.status === "ENDED" || detail.status === "CANCELLED";
  const beforeStart = detail.status === "SCHEDULED" && !hasOpened;
  const pastDeadline = !closed && (observedDeadline === detail.endsAt
    || (anchor !== undefined && anchor.serverTimeMs >= Date.parse(detail.endsAt)));
  const openForBids = !closed && !beforeStart && !pastDeadline;
  const priceLimit = exceedsBidCeiling(detail.currentPrice);
  const receiptSlot = bidReceiptSlot(apiBaseUrl, auctionId, cognitoAccess?.token());
  const displayedStatus = hasOpened ? "ACTIVE" : detail.status;
  const status = auctionStatus[displayedStatus];
  const outcome = detail.outcome === "SOLD" && detail.finalPrice !== null
    ? `낙찰 · ${detail.finalPrice.toLocaleString("ko-KR")}원`
    : detail.outcome === "UNSOLD" ? "유찰" : "경매 결과를 확인 중입니다.";
  return <PageLayout><section className="auction-detail" aria-labelledby="auction-detail-title">
    <h1 id="auction-detail-title">{detail.title}</h1>
    <div className="auction-detail__workspace">
      <div className="auction-detail__product">
        {detail.hasThumbnail
          ? <AuctionPhotos detail={detail} client={resolvedClient} apiBaseUrl={apiBaseUrl} />
          : <section className="auction-detail__gallery" aria-label="출품 사진"><AuctionPhoto alt={detail.title} /></section>}
        <AuctionProductInfo product={detail.product} />
      </div>
      <section className="auction-detail__trade" aria-label="경매 정보">
        <dl className="auction-summary">
          <div>
            <dt>현재가</dt>
            <dd className="auction-detail__price">{detail.currentPrice.toLocaleString("ko-KR")}원</dd>
            {detail.acceptedBidCount === 0 && detail.currentPrice === detail.startingPrice &&
              <dd className="auction-detail__bid-rule">아직 승인된 입찰이 없어 시작가가 적용돼요.</dd>}
          </div>
          <div className="auction-summary__status"><dt>경매 상태</dt><dd data-auction-status={pastDeadline ? "FINALIZING" : displayedStatus}>
            <Badge tone={pastDeadline ? "warning" : status?.tone}>
              {pastDeadline ? "마감 처리 중" : status?.text ?? "상태 확인 불가"}
            </Badge>
          </dd></div>
          {detail.startingPrice !== undefined && <div><dt>시작가</dt><dd>{detail.startingPrice.toLocaleString("ko-KR")}원</dd></div>}
          {openForBids && detail.minimumBid != null && <div><dt>최소 입찰가</dt><dd>{detail.minimumBid.toLocaleString("ko-KR")}원</dd></div>}
          {detail.acceptedBidCount !== undefined && <div><dt>승인 입찰 요청</dt><dd>{detail.acceptedBidCount.toLocaleString("ko-KR")}건</dd></div>}
          <div className="auction-summary__deadline"><dt>마감 시각</dt><dd>
            <AuctionDeadline endsAt={detail.endsAt} anchor={state.timeAnchor}
              showRemaining={!closed} onElapsed={setObservedDeadline} onRefresh={load} />
          </dd></div>
        </dl>
        {credential && reconnecting && <StatusMessage kind="warning">실시간 연결을 다시 시도하고 있어요.</StatusMessage>}
        {state.refreshFailed && <div className="auction-detail-message">
          <StatusMessage kind="error">최신 경매 상태를 확인하지 못했습니다. 이전 조회 결과를 표시합니다.</StatusMessage>
          <Button variant="secondary" onClick={load}>다시 조회</Button>
        </div>}
        <div className="auction-detail__actions">
          <WatchlistButton auctionId={auctionId} title={detail.title} saved={mark.saved?.has(auctionId)}
            retryStatus={mark.failed ? mark.retry : undefined} showLabel />
          {beforeStart && <StatusMessage kind="empty">{opensAt === undefined ? "시작 시각을 확인한 뒤 입찰할 수 있어요."
            : `${deadlineFormat.format(opensAt)} UTC부터 입찰할 수 있어요.`}</StatusMessage>}
          {state.extended && !closed && <StatusMessage kind="warning">경매 마감 시각이 연장되었습니다.</StatusMessage>}
          {openForBids && !priceLimit && <p className="auction-detail__bid-rule">마감까지 5분 미만 남은 시점에 입찰이 승인되면 기존 마감에서 5분 연장돼요.</p>}
          {openForBids && priceLimit &&
            <StatusMessage kind="warning">최대 금액 범위 안에서 더 이상 입찰할 수 없어요.</StatusMessage>}
          {closed &&
            <section className="auction-result" aria-labelledby="public-auction-result-title">
              <h2 id="public-auction-result-title">공개 경매 결과</h2>
              <StatusMessage kind={detail.status === "CANCELLED" ? "warning" : detail.outcome === "SOLD" ? "success" : "empty"}>
                {detail.status === "CANCELLED" ? "취소된 경매입니다." : outcome}
              </StatusMessage>
            </section>}
          {credential ? <BidRequestForm key={receiptSlot} auctionId={auctionId} client={protectedClient}
            receiptSlot={receiptSlot} readOnly={!openForBids} settlement={bidResult} bidUnavailable={priceLimit} reconnecting={reconnecting} />
            : openForBids && !priceLimit && <a className="ui-button ui-button--primary ui-button--md" href="/login">로그인하고 입찰하기</a>}
        </div>
        {credential && detail.status === "ENDED" && detail.outcome === "SOLD" &&
          <PrivateAuctionOutcome key={receiptSlot} auctionId={auctionId} client={protectedClient} />}
      </section>
    </div>
  </section></PageLayout>;
}

function AuctionProductInfo({ product }: Readonly<{ product: AuctionDetail["product"] }>) {
  const category = product && Object.hasOwn(searchCategories, product.categoryId)
    ? searchCategories[product.categoryId as keyof typeof searchCategories] : product?.categoryId;
  const condition = conditionGrades.find(([grade]) => grade === product?.conditionGrade)?.[1];
  return <section className="auction-product-info" aria-labelledby="auction-product-info-title">
    <h2 id="auction-product-info-title">상품 정보</h2>
    {(category || condition) && <dl>
      {category && <div><dt>카테고리</dt><dd>{category}</dd></div>}
      {condition && <div><dt>상품 상태</dt><dd>{condition}</dd></div>}
    </dl>}
    <p>{product?.description || "상품 설명을 확인할 수 없습니다."}</p>
  </section>;
}

function AuctionDeadline({ endsAt, anchor, showRemaining, onElapsed, onRefresh }: Readonly<{
  endsAt: string; anchor?: AuctionTimeAnchor; showRemaining: boolean; onElapsed(endsAt: string): void; onRefresh(): void;
}>) {
  const [monotonicNow, setMonotonicNow] = useState(() => performance.now());
  const deadline = Date.parse(endsAt);
  const now = anchor ? estimatedServerTime(anchor, monotonicNow) : undefined;
  const elapsed = showRemaining && now !== undefined && deadline <= now;
  const ticking = showRemaining && Number.isFinite(deadline) && !!anchor && !elapsed;
  useEffect(() => {
    if (!ticking) return;
    const timer = window.setInterval(() => setMonotonicNow(performance.now()), 1_000);
    return () => window.clearInterval(timer);
  }, [ticking]);
  useEffect(() => {
    if (elapsed) onElapsed(endsAt);
  }, [elapsed, endsAt, onElapsed]);
  const remaining = now === undefined ? undefined : remainingTime(deadline, now);
  return <>
    {showRemaining && <strong>{elapsed ? remaining : remaining ? `남은 시간 ${remaining}` : "남은 시간 확인 불가"}</strong>}
    {Number.isFinite(deadline) ? <time dateTime={endsAt}>{deadlineFormat.format(deadline)} UTC</time> : <span>마감 시각 확인 불가</span>}
    {elapsed && <Button variant="secondary" size="sm" onClick={onRefresh}>상태 다시 확인</Button>}
  </>;
}

function AuctionPhotos({ detail, client, apiBaseUrl }: Readonly<{ detail: AuctionDetail; client: ApiClient; apiBaseUrl: string }>) {
  const [ids, setIds] = useState<readonly string[]>();
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [selected, setSelected] = useState(0);
  const path = `/api/v1/auctions/${encodeURIComponent(detail.auctionId)}/images`;
  useEffect(() => {
    let active = true;
    client.get<{ imageIds: string[] }>(path)
      .then(({ imageIds }) => { if (active) setIds(imageIds); })
      .catch(() => { if (active) setFailed(true); });
    return () => { active = false; };
  }, [attempt, client, path]);

  const src = (id: string) => joinApiUrl(apiBaseUrl, `${path}/${encodeURIComponent(id)}`);
  const shown = ids?.[selected];
  return <section aria-label="출품 사진" className="auction-detail__gallery">
    {failed ? <div className="auction-photo auction-detail__photo-message">
      <StatusMessage kind="error">사진을 조회하지 못했어요.</StatusMessage>
      <Button variant="secondary" onClick={() => { setFailed(false); setAttempt(attempt + 1); }}>사진 다시 조회</Button>
    </div> : !ids ? <div className="auction-photo"><span>사진을 불러오는 중이에요.</span></div>
      : <AuctionPhoto key={shown} src={shown ? src(shown) : undefined} alt={`${detail.title} 사진 ${selected + 1}`}
          failureText="사진을 불러오지 못했어요." />}
    {ids && ids.length > 1 && <div className="auction-detail__thumbs" role="group" aria-label="상품 사진 선택">
      {ids.map((id, index) => <button key={id} type="button" aria-label={`사진 ${index + 1} 보기`}
        aria-pressed={index === selected} onClick={() => setSelected(index)}>
        <AuctionPhoto src={src(id)} alt="" failureText="—" />
      </button>)}
    </div>}
  </section>;
}
