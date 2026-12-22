import { useEffect, useState } from "react";
import { Link, NavLink, Outlet, useMatch, useSearchParams } from "react-router-dom";
import { useAuth } from "../../features/auth/auth-context";
import type { SearchItem } from "../../features/listing-search/search-state";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";
import { AuctionPhoto } from "../../shared/ui/AuctionPhoto";
import { Badge, StatusMessage } from "../../shared/ui/Feedback";
import { bidHistoryStates, type BidHistoryPage } from "./bid-history";

const browsePath = "/listings?status=ACTIVE&sort=ENDING_SOON";

export function MyActivityLayout() {
  const bids = useMatch("/me/bids");
  const [params] = useSearchParams();
  const won = Boolean(bids && params.get("state") === "WON");
  return <main className="member-shell">
    <div className="ui-page member-page">
      <h1>마이페이지</h1>
      <div className="member-workspace">
        <nav className="member-page__nav" aria-label="마이페이지 메뉴">
          <NavLink to="/me" end>경매 활동</NavLink>
          <Link to="/me/bids" aria-current={bids && !won ? "page" : undefined}>내 입찰</Link>
          <Link to="/me/bids?state=WON" aria-current={won ? "page" : undefined}>낙찰 내역</Link>
          <NavLink to="/me/sales">내 판매</NavLink>
          <NavLink to="/me/trades">거래 내역</NavLink>
          <NavLink to="/me/watchlist">관심 경매</NavLink>
          <NavLink to="/me/notifications">경매 알림</NavLink>
          <NavLink to="/me/settings">계정 설정</NavLink>
        </nav>
        <div className="member-workspace__content"><Outlet /></div>
      </div>
    </div>
  </main>;
}

type Resource<T> = { state: "loading" | "error" } | { state: "ready"; data: T | null };

function useActivityResource<T>(apiBaseUrl: string, path: string, access?: AccessTokenSource, allowMissing = false) {
  const [result, setResult] = useState<Resource<T>>({ state: "loading" });
  useEffect(() => {
    const controller = new AbortController();
    const request = access ? protectApiRequest(apiBaseUrl, fetch, access) : fetch;
    setResult({ state: "loading" });
    void (async () => {
      try {
        const response = await request(joinApiUrl(apiBaseUrl, path), {
          signal: controller.signal, headers: { Accept: "application/json" },
        });
        const missing = allowMissing && response.status === 404;
        if (!response.ok && !missing) throw new Error("Activity request failed");
        const data: T | null = missing ? null : await response.json();
        if (!controller.signal.aborted) setResult({ state: "ready", data });
      } catch {
        if (!controller.signal.aborted) setResult({ state: "error" });
      }
    })();
    return () => controller.abort();
  }, [access, allowMissing, apiBaseUrl, path]);
  return result;
}

export function MyActivityPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  const { cognitoAccess } = useAuth();
  if (!cognitoAccess) return null;
  return <ActivityOverview key={cognitoAccess.id} apiBaseUrl={apiBaseUrl} access={cognitoAccess} />;
}

function ActivityOverview({ apiBaseUrl, access }: Readonly<{ apiBaseUrl: string; access: AccessTokenSource }>) {
  const profile = useActivityResource<{ nickname: string }>(apiBaseUrl, "/api/v1/me/profile", access, true);
  const bids = useActivityResource<BidHistoryPage>(apiBaseUrl, "/api/v1/me/bids", access);
  const listings = useActivityResource<{ items: SearchItem[] }>(apiBaseUrl, "/api/v1/listings/search?status=ACTIVE&sort=ENDING_SOON");
  const nickname = profile.state === "ready" ? profile.data?.nickname : undefined;
  const recent = bids.state === "ready" ? bids.data?.items.slice(0, 3) ?? [] : [];
  const auctions = listings.state === "ready"
    ? listings.data?.items.filter((item): item is SearchItem & { auctionId: string } => Boolean(item.auctionId)).slice(0, 3) ?? [] : [];

  return <section className="member-activity" aria-labelledby="member-activity-title">
    <header className="member-overview">
      <div>
        <h2 id="member-activity-title">경매 활동</h2>
        {nickname && <p>{nickname} 님</p>}
        {profile.state === "ready" && !profile.data && <p>입찰과 판매에 사용할 닉네임을 등록하세요.</p>}
        {profile.state === "error" && <p role="status">프로필을 불러오지 못했습니다.</p>}
      </div>
      <div className="member-overview__actions">
        <Link className="ui-button ui-button--secondary" to="/me/settings">{profile.state === "ready" && !profile.data ? "프로필 등록" : "프로필 설정"}</Link>
        <Link className="ui-button ui-button--secondary" to="/listings/new">상품 등록</Link>
      </div>
    </header>

    <section className="member-panel" aria-labelledby="member-recent-bids">
      <div className="member-panel__heading">
        <h3 id="member-recent-bids">참여한 경매</h3>
        <Link to="/me/bids">입찰 내역 전체</Link>
      </div>
      <div className="member-panel__filters" aria-label="내 입찰 바로가기" role="group">
        <Link to="/me/bids?state=LEADING">현재 선두</Link>
        <Link to="/me/bids?state=OUTBID">추월됨</Link>
        <Link to="/me/bids?state=WON">낙찰</Link>
      </div>
      {bids.state === "loading" && <StatusMessage kind="loading">입찰 내역을 불러오는 중입니다.</StatusMessage>}
      {bids.state === "error" && <StatusMessage kind="error">입찰 내역을 불러오지 못했습니다. 입찰 내역에서 다시 확인할 수 있어요.</StatusMessage>}
      {bids.state === "ready" && !recent.length && <p className="member-panel__empty">아직 승인된 입찰이 없습니다.</p>}
      {recent.length > 0 && <ul className="member-bid-preview">
        {recent.map(item => <li key={item.auctionId}>
          <Link to={"/auctions/" + encodeURIComponent(item.auctionId)}>{item.title}</Link>
          <Badge tone={bidHistoryStates[item.state].tone}>{bidHistoryStates[item.state].label}</Badge>
          <span>{item.finalPrice === null ? "현재가" : "낙찰가"} <strong>{(item.finalPrice ?? item.currentPrice).toLocaleString("ko-KR")}원</strong></span>
        </li>)}
      </ul>}
    </section>

    <section className="member-panel" aria-labelledby="member-market-title">
      <div className="member-panel__heading">
        <h3 id="member-market-title">마감이 가까운 경매</h3>
        <Link to={browsePath}>경매 둘러보기</Link>
      </div>
      {listings.state === "loading" && <StatusMessage kind="loading">상품을 불러오는 중입니다.</StatusMessage>}
      {listings.state === "error" && <StatusMessage kind="error">경매 목록을 불러오지 못했습니다.</StatusMessage>}
      {listings.state === "ready" && !auctions.length && <p className="member-panel__empty">진행 중인 경매가 없습니다.</p>}
      {auctions.length > 0 && <ul className="member-market">
        {auctions.map(item => {
          const path = "/auctions/" + encodeURIComponent(item.auctionId);
          return <li key={item.productId}>
            <Link to={path}>
              <AuctionPhoto src={item.hasThumbnail ? joinApiUrl(apiBaseUrl, "/api/v1" + path + "/images/thumbnail") : undefined} alt="" />
              <strong>{item.title}</strong>
            </Link>
            <p>현재가 <strong>{item.currentPrice.toLocaleString("ko-KR")}원</strong></p>
          </li>;
        })}
      </ul>}
    </section>
  </section>;
}
