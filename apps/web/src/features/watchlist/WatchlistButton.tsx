import { useState } from "react";
import { useWatchlist } from "./watchlist";

type Props = Readonly<{
  auctionId: string;
  title: string;
  saved?: boolean | undefined;
  retryStatus?: (() => void) | undefined;
  onRemoved?: (() => void) | undefined;
  showLabel?: boolean;
}>;

export function WatchlistButton({ auctionId, title, saved, retryStatus, onRemoved, showLabel }: Props) {
  const watchlist = useWatchlist();
  const [failed, setFailed] = useState(false);
  if (!watchlist) return null;

  const marked = watchlist.changed.get(auctionId) ?? saved;
  const pending = watchlist.pending.has(auctionId);
  const verifying = marked === undefined && !retryStatus;
  const action = marked ? "관심 경매 해제" : "관심 경매 저장";
  const label = marked === undefined && retryStatus ? "관심 경매 상태 다시 확인" : action;
  return <span className="watchlist-control">
    <button className="watchlist-control__button" type="button" aria-label={title + " " + label}
      aria-pressed={marked} aria-busy={verifying || pending} disabled={pending || verifying}
      onClick={() => {
        if (marked === undefined) {
          retryStatus?.();
          return;
        }
        setFailed(false);
        void watchlist.change(auctionId, !marked).then(changed => {
          if (changed && marked) onRemoved?.();
        }).catch(() => setFailed(true));
      }}>
      <span aria-hidden="true">{marked ? "★" : "☆"}</span>
      {showLabel && <span>{label}</span>}
    </button>
    {failed && <span className="watchlist-control__feedback" role="alert">관심 경매를 변경하지 못했어요. 다시 눌러 주세요.</span>}
    {marked === undefined && retryStatus && !showLabel &&
      <span className="watchlist-control__feedback" role="status">별표를 눌러 상태를 다시 확인하세요.</span>}
  </span>;
}
