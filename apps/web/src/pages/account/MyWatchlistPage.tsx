import { Link } from "react-router-dom";
import { WatchlistButton } from "../../features/watchlist/WatchlistButton";
import { AuctionHistoryPage, type AuctionHistoryItem } from "./AuctionHistoryPage";
import { listingHistoryStates } from "./listing-history-states";

export function MyWatchlistPage({ apiBaseUrl }: Readonly<{ apiBaseUrl: string }>) {
  return <AuctionHistoryPage<AuctionHistoryItem>
    apiBaseUrl={apiBaseUrl}
    endpoint="/api/v1/me/watchlist"
    statuses={listingHistoryStates}
    title={() => "관심 경매"}
    label="저장한 경매"
    emptyMessage="아직 저장한 경매가 없습니다."
    action={<Link className="ui-button ui-button--secondary" to="/listings?status=ACTIVE&sort=ENDING_SOON">경매 둘러보기</Link>}
    rowAction={(item, onRemoved) => <WatchlistButton auctionId={item.auctionId} title={item.title} saved onRemoved={onRemoved} />}
  />;
}
