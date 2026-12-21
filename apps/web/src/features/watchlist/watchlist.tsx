import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { useAuth } from "../auth/auth-context";
import { joinApiUrl, protectApiRequest, type AccessTokenSource } from "../../shared/api/api-client";

type Watchlist = {
  changed: ReadonlyMap<string, boolean>;
  pending: ReadonlySet<string>;
  lookup(ids: readonly string[], signal: AbortSignal): Promise<ReadonlySet<string>>;
  change(id: string, saved: boolean): Promise<boolean>;
};

const WatchlistContext = createContext<Watchlist | null>(null);

export function WatchlistProvider({ apiBaseUrl, children }: Readonly<{ apiBaseUrl: string; children: ReactNode }>) {
  const { cognitoAccess } = useAuth();
  return cognitoAccess
    ? <SessionWatchlist key={cognitoAccess.id} apiBaseUrl={apiBaseUrl} access={cognitoAccess}>{children}</SessionWatchlist>
    : children;
}

function SessionWatchlist({ apiBaseUrl, access, children }: Readonly<{
  apiBaseUrl: string; access: AccessTokenSource; children: ReactNode;
}>) {
  const [changed, setChanged] = useState<ReadonlyMap<string, boolean>>(() => new Map());
  const [pending, setPending] = useState<ReadonlySet<string>>(() => new Set());
  const inFlight = useRef(new Set<string>());
  const send = useMemo(() => protectApiRequest(apiBaseUrl, fetch, access), [apiBaseUrl, access]);

  const lookup = useCallback(async (ids: readonly string[], signal: AbortSignal) => {
    const saved = new Set<string>();
    for (let offset = 0; offset < ids.length; offset += 50) {
      const params = new URLSearchParams();
      for (const id of ids.slice(offset, offset + 50)) params.append("auctionId", id);
      const response = await send(joinApiUrl(apiBaseUrl, "/api/v1/me/watchlist/status?" + params), { signal });
      if (!response.ok) throw new Error("Watchlist status failed");
      const result: { savedAuctionIds: string[] } = await response.json();
      for (const id of result.savedAuctionIds) saved.add(id);
    }
    return saved;
  }, [apiBaseUrl, send]);

  const change = useCallback(async (id: string, saved: boolean) => {
    if (inFlight.current.has(id)) return false;
    inFlight.current.add(id);
    setPending(new Set(inFlight.current));
    try {
      const response = await send(joinApiUrl(apiBaseUrl, "/api/v1/me/watchlist/" + encodeURIComponent(id)), {
        method: "PATCH",
        headers: { Accept: "application/json", "Content-Type": "application/json" },
        body: JSON.stringify({ saved }),
      });
      if (!response.ok) throw new Error("Watchlist update failed");
      const confirmed: { saved: boolean } = await response.json();
      setChanged(previous => new Map(previous).set(id, confirmed.saved));
      return true;
    } finally {
      inFlight.current.delete(id);
      setPending(new Set(inFlight.current));
    }
  }, [apiBaseUrl, send]);

  return <WatchlistContext.Provider value={{ changed, pending, lookup, change }}>{children}</WatchlistContext.Provider>;
}

export function useWatchlist() {
  return useContext(WatchlistContext);
}

export function useWatchlistStatuses(ids: readonly string[]) {
  const lookup = useWatchlist()?.lookup;
  const [result, setResult] = useState<{ ids: readonly string[]; saved?: ReadonlySet<string>; failed?: true }>();
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    if (!lookup || !ids.length) return;
    const controller = new AbortController();
    void lookup(ids, controller.signal).then(saved => {
      if (!controller.signal.aborted) setResult({ ids, saved });
    }).catch(() => {
      if (!controller.signal.aborted) setResult({ ids, failed: true });
    });
    return () => controller.abort();
  }, [attempt, ids, lookup]);

  return {
    saved: result?.ids === ids ? result.saved : undefined,
    failed: result?.ids === ids && result.failed === true,
    retry: () => {
      setResult(undefined);
      setAttempt(previous => previous + 1);
    },
  };
}
