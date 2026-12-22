import { Link } from "react-router-dom";
import { AuctionHistoryPage } from "./AuctionHistoryPage";
import { bidHistoryStates, type BidEntry } from "./bid-history";

export function MyBidHistoryPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  return <AuctionHistoryPage<BidEntry>
    apiBaseUrl={apiBaseUrl}
    endpoint="/api/v1/me/bids"
    statuses={bidHistoryStates}
    title={filter => filter === "WON" ? "낙찰 내역" : "내 입찰"}
    label="입찰한 경매"
    emptyMessage="아직 승인된 입찰이 없습니다."
    emptyAction={<Link to="/listings?sort=RELEVANCE">경매 둘러보기</Link>}
    rowAction={item => item.state === "WON" && <Link className="ui-button ui-button--secondary"
      to={`/me/trades/${encodeURIComponent(item.auctionId)}`} aria-label={item.title + " 거래 확인"}>거래 확인</Link>}
    privateAmount={item => ({
      label: item.lastBidKind === "AUTO_MAX" ? "마지막 제출 최대가" : "내 최근 입찰가",
      amount: item.lastSubmittedAmount,
    })}
  />;
}
