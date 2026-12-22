import { fixtureAccess } from "../../features/auth/test-member.fixture";
import { act, cleanup, fireEvent, render as renderComponent, screen, waitFor, within } from "@testing-library/react";
import type { ReactElement } from "react";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError, type ApiClient } from "../../shared/api/api-client";
import { AuctionDetailPage } from "./AuctionDetailPage";

function render(element: ReactElement) {
  return renderComponent(element, { wrapper: MemoryRouter });
}

const detail = { auctionId: "auction-1", title: "카메라", hasThumbnail: false, currentPrice: 21_000, endsAt: "2030-01-01T12:00:00Z", status: "ACTIVE" as const, auctionVersion: 2, outcome: null, finalPrice: null };
const updated = { ...detail, currentPrice: 22_000, auctionVersion: 3 };
const sold = { ...detail, status: "ENDED", outcome: "SOLD", finalPrice: 21_000 } as const;
const outcomePath = "/api/v1/me/auctions/auction-1/outcome";
const baseProps = { auctionId: detail.auctionId, apiBaseUrl: "https://api", wsBaseUrl: "wss://api" };

const { subscribe } = vi.hoisted(() => ({
  subscribe: vi.fn<typeof import("../../features/auction-realtime/auction-realtime-client").subscribeAuctionUpdates>(() => () => {}),
}));
vi.mock("../../features/auction-realtime/auction-realtime-client", () => ({
  subscribeAuctionUpdates: subscribe,
}));

afterEach(() => { cleanup(); vi.restoreAllMocks(); subscribe.mockClear(); vi.useRealTimers(); vi.unstubAllGlobals(); });

describe("AuctionDetailPage", () => {
  it.each([-1, 0, 1])("uses the scheduled start for the first bid at server offset %sms", async (offset) => {
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout", "setInterval", "clearInterval", "performance"] });
    const start = Date.parse("2030-01-01T11:58:20Z");
    const get = vi.fn().mockResolvedValue({ ...detail, status: "SCHEDULED", startsAt: new Date(start).toISOString(),
      serverTime: new Date(start + offset).toISOString() });
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("opening-bidder")} client={{ get, post: vi.fn() }} />);
    await act(async () => {});
    expect(screen.getByText(offset < 0 ? "시작 전" : "진행 중")).toBeVisible();
    if (offset < 0) expect(screen.queryByRole("form", { name: "입찰 요청" })).not.toBeInTheDocument();
    else expect(screen.getByRole("form", { name: "입찰 요청" })).toBeVisible();
  });

  it("opens an already-visible scheduled detail at the server-anchored start without a new event or wall clock", async () => {
    vi.useFakeTimers({ toFake: ["Date", "setTimeout", "clearTimeout", "setInterval", "clearInterval", "performance"] });
    vi.setSystemTime(new Date("2040-01-01"));
    const get = vi.fn().mockResolvedValue({ ...detail, status: "SCHEDULED",
      startsAt: "2030-01-01T11:58:20Z", serverTime: "2030-01-01T11:58:19.999Z" });
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("opening-bidder")} client={{ get, post: vi.fn() }} />);
    await act(async () => {});
    expect(screen.getByText("시작 전")).toBeVisible();
    expect(screen.queryByRole("form", { name: "입찰 요청" })).not.toBeInTheDocument();
    act(() => vi.advanceTimersByTime(1));
    expect(screen.getByText("진행 중")).toBeVisible();
    expect(screen.getByRole("form", { name: "입찰 요청" })).toBeVisible();
    expect(get).toHaveBeenCalledTimes(1);
  });

  it.each(["2020-01-01", "2040-01-01"])("uses the same server countdown with wall clock %s", async (clock) => {
    vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval", "performance"] });
    vi.setSystemTime(new Date(clock));
    const get = vi.fn().mockResolvedValue({ ...detail, serverTime: "2030-01-01T11:58:20Z" });
    render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} />);
    await act(async () => {});
    expect(screen.getByText("남은 시간 1분")).toBeVisible();
    vi.setSystemTime(new Date("2050-01-01"));
    act(() => vi.advanceTimersByTime(60_000));
    expect(screen.getByText("남은 시간 1분 미만")).toBeVisible();
    act(() => vi.advanceTimersByTime(40_000));
    expect(screen.getByText("마감 시각 지남")).toBeVisible();
    expect(screen.getByText("마감 처리 중")).toBeVisible();
    expect(screen.queryByRole("heading", { name: "공개 경매 결과" })).not.toBeInTheDocument();
    expect(get).toHaveBeenCalledTimes(1);

    get.mockResolvedValueOnce({ ...sold, auctionVersion: 3, serverTime: detail.endsAt });
    await act(async () => { fireEvent.click(screen.getByRole("button", { name: "상태 다시 확인" })); });
    expect(screen.getByText("낙찰 · 21,000원")).toBeVisible();
    expect(screen.queryByText("마감 시각 지남")).not.toBeInTheDocument();
  });

  it("reads product information and shows the server minimum bid without treating description as HTML", async () => {
    const description = "렌즈 상태를 확인했습니다.\n<script>fixture</script>";
    const get = vi.fn().mockResolvedValue({
      ...detail, startingPrice: 10_000, minimumBid: 22_000, acceptedBidCount: 2,
      product: { categoryId: "DIGITAL", conditionGrade: "GOOD", description },
    });
    render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} />);
    const product = await screen.findByRole("region", { name: "상품 정보" });
    expect(within(product).getByText("디지털·가전")).toBeVisible();
    expect(within(product).getByText("좋음")).toBeVisible();
    expect(within(product).getByText(description.replace("\n", " "))).toBeVisible();
    expect(product.querySelector("script")).toBeNull();
    expect(screen.getByText("시작가").parentElement).toHaveTextContent("10,000원");
    expect(screen.getByText("최소 입찰가").parentElement).toHaveTextContent("22,000원");
    expect(screen.getByText("승인 입찰 요청").parentElement).toHaveTextContent("2건");
  });

  it("retains the UTC deadline when the initial server clock is unavailable", async () => {
    const get = vi.fn().mockResolvedValue({ ...detail, serverTime: "not a timestamp" });
    render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} />);
    expect(await screen.findByText("남은 시간 확인 불가")).toBeVisible();
    expect(screen.getByText(/2030/).closest("time")).toHaveAttribute("datetime", detail.endsAt);
  });

  it("refreshes on reconnection and tab return without accepting a superseded response", async () => {
    const visibility = vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
    let resolveDelayed!: (value: unknown) => void;
    const first = { ...detail, status: "SCHEDULED", serverTime: "2030-01-01T11:58:20Z" };
    const extended = { ...detail, endsAt: "2030-01-01T12:05:00Z", auctionVersion: 3, serverTime: "2030-01-01T11:59:30Z" };
    const get = vi.fn().mockResolvedValueOnce(first)
      .mockReturnValueOnce(new Promise(resolve => { resolveDelayed = resolve; })).mockResolvedValueOnce(extended)
      .mockRejectedValueOnce(new ApiError(503));
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={{ get, post: vi.fn() }} />);
    expect(await screen.findByText("남은 시간 1분")).toBeVisible();
    expect(screen.getByText("시작 전")).toBeVisible();
    const reloadFromSocket = subscribe.mock.calls[0]![3];
    act(reloadFromSocket);
    visibility.mockReturnValue("hidden");
    fireEvent(document, new Event("visibilitychange"));
    expect(get).toHaveBeenCalledTimes(2);
    visibility.mockReturnValue("visible");
    fireEvent(document, new Event("visibilitychange"));
    expect(await screen.findByText("남은 시간 5분")).toBeVisible();

    await act(async () => { resolveDelayed({ ...extended, auctionVersion: 4, serverTime: "2030-01-01T12:05:00Z" }); });
    expect(screen.getByText("남은 시간 5분")).toBeVisible();
    act(reloadFromSocket);
    expect(await screen.findByRole("alert")).toHaveTextContent("이전 조회 결과를 표시합니다.");
    expect(screen.getByText("남은 시간 5분")).toBeVisible();
  });

  it("loads only once for duplicate public versions while loading and after success", async () => {
    let finish!: (value: typeof updated) => void;
    const get = vi.fn().mockResolvedValueOnce(detail)
      .mockReturnValueOnce(new Promise(resolve => { finish = resolve; })).mockResolvedValue(updated);
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={{ get, post: vi.fn() }} />);
    await screen.findByText("21,000원");
    get.mockClear();
    const notify: (version: number) => void = subscribe.mock.calls[0]![3];

    await act(async () => { notify(3); notify(3); });
    expect(get).toHaveBeenCalledTimes(1);
    await act(async () => { finish(updated); });
    expect(screen.getByText("22,000원")).toBeVisible();
    await act(async () => { notify(3); notify(2); });
    expect(get).toHaveBeenCalledTimes(1);
  });

  it("starts a newer public refresh immediately and keeps it active when the older one fails late", async () => {
    let failOlder!: (error: unknown) => void;
    let finishNewer!: (value: typeof updated) => void;
    const get = vi.fn().mockResolvedValueOnce(detail)
      .mockReturnValueOnce(new Promise((_, reject) => { failOlder = reject; }))
      .mockReturnValueOnce(new Promise(resolve => { finishNewer = resolve; })).mockResolvedValue(updated);
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={{ get, post: vi.fn() }} />);
    await screen.findByText("21,000원");
    const notify: (version: number) => void = subscribe.mock.calls[0]![3];

    act(() => { notify(3); notify(4); });
    expect(get).toHaveBeenCalledTimes(3);
    await act(async () => { failOlder(new ApiError(503)); notify(3); });
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    act(() => { notify(4); });
    expect(get).toHaveBeenCalledTimes(3);
    await act(async () => { finishNewer({ ...updated, auctionVersion: 4, currentPrice: 23_000 }); });
    expect(screen.getByText("23,000원")).toBeVisible();
  });

  it.each([
    ["a failed GET", () => Promise.reject(new ApiError(503))],
    ["a different auction", () => Promise.resolve({ ...updated, auctionId: "another-auction" })],
    ["an older snapshot", () => Promise.resolve(detail)],
  ] as const)("allows the same public version to retry after %s", async (_name, lookup) => {
    const get = vi.fn().mockResolvedValueOnce(detail).mockImplementationOnce(lookup).mockResolvedValueOnce(updated);
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={{ get, post: vi.fn() }} />);
    await screen.findByText("21,000원");
    const notify: (version: number) => void = subscribe.mock.calls[0]![3];

    await act(async () => { notify(3); });
    expect(screen.getByText("21,000원")).toBeVisible();
    await act(async () => { notify(3); });
    expect(get).toHaveBeenCalledTimes(3);
    expect(screen.getByText("22,000원")).toBeVisible();
  });

  it("still lets reconnect and the manual retry load a confirmed version", async () => {
    const get = vi.fn().mockResolvedValueOnce(detail).mockResolvedValueOnce(updated)
      .mockRejectedValueOnce(new ApiError(503)).mockResolvedValueOnce(updated);
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={{ get, post: vi.fn() }} />);
    await screen.findByText("21,000원");
    const refresh: (version?: number) => void = subscribe.mock.calls[0]![3];
    await act(async () => { refresh(3); });
    expect(screen.getByText("22,000원")).toBeVisible();

    await act(async () => { refresh(); });
    expect(screen.getByRole("alert")).toHaveTextContent("이전 조회 결과를 표시합니다.");
    await act(async () => { fireEvent.click(screen.getByRole("button", { name: "다시 조회" })); });
    expect(get).toHaveBeenCalledTimes(4);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("coalesces the pending version even when reconnect replaces its request", async () => {
    let finishReconnect!: (value: typeof updated) => void;
    const get = vi.fn().mockResolvedValueOnce(detail).mockReturnValueOnce(new Promise(() => {}))
      .mockReturnValueOnce(new Promise(resolve => { finishReconnect = resolve; })).mockResolvedValue(updated);
    render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={{ get, post: vi.fn() }} />);
    await screen.findByText("21,000원");
    const refresh = subscribe.mock.calls[0]![3];

    act(() => { refresh(3); refresh(); refresh(3); });
    expect(get).toHaveBeenCalledTimes(3);
    await act(async () => { finishReconnect(updated); });
    expect(screen.getByText("22,000원")).toBeVisible();
  });

  it("renders ordered public photos and falls back for an individual missing photo", async () => {
    const get = vi.fn()
      .mockResolvedValueOnce({ ...detail, hasThumbnail: true })
      .mockResolvedValueOnce({ imageIds: ["front", "back"] });
    render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} />);
    const first = await screen.findByRole("img", { name: "카메라 사진 1" });
    expect(first).toHaveAttribute("src", "https://api/api/v1/auctions/auction-1/images/front");
    expect(get).toHaveBeenLastCalledWith("/api/v1/auctions/auction-1/images");
    fireEvent.error(first);
    expect(screen.getByText("사진을 불러오지 못했어요.")).toBeVisible();
    const next = screen.getByRole("button", { name: "사진 2 보기" });
    fireEvent.click(next);
    expect(next).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByRole("img", { name: "카메라 사진 2" })).toBeVisible();
    expect(screen.getByRole("heading", { name: "카메라" })).toBeVisible();
  });

  it("does not show a bid form for cancelled auctions or guess an unpublished outcome", async () => {
    for (const [status, message] of [["CANCELLED", "취소된 경매입니다."], ["ENDED", "경매 결과를 확인 중입니다."]] as const) {
      const client = { get: vi.fn().mockResolvedValue({ ...detail, status }), post: vi.fn() };
      const view = render(<AuctionDetailPage {...baseProps} cognitoAccess={fixtureAccess("bidder-a")} client={client} />);
      expect(await screen.findByText(message)).toBeVisible();
      expect(screen.queryByRole("form", { name: "입찰 요청" })).not.toBeInTheDocument();
      expect(screen.queryByText("유찰", { exact: true })).not.toBeInTheDocument();
      view.unmount();
    }
  });

  it("retries an initial public snapshot error", async () => {
    const client = { get: vi.fn().mockRejectedValueOnce(new ApiError(503)).mockResolvedValueOnce(detail), post: vi.fn() };
    render(<AuctionDetailPage {...baseProps} client={client} />);
    expect(await screen.findByRole("alert")).toHaveTextContent("경매 정보를 불러오지 못했습니다.");
    fireEvent.click(screen.getByRole("button", { name: "다시 조회" }));
    expect(await screen.findByRole("heading", { name: "카메라" })).toBeVisible();
  });

  it("keeps the trade panel visible when the photo list fails and retries only the photos", async () => {
    const get = vi.fn().mockResolvedValueOnce({ ...detail, hasThumbnail: true })
      .mockRejectedValueOnce(new ApiError(503)).mockResolvedValueOnce({ imageIds: [] });
    render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} />);
    expect(await screen.findByRole("alert")).toHaveTextContent("사진을 조회하지 못했어요.");
    expect(screen.getByText("21,000원")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "사진 다시 조회" }));
    expect(await screen.findByText("사진 없음")).toBeVisible();
    expect(get.mock.calls.map(([path]) => path)).toEqual([
      "/api/v1/auctions/auction-1", "/api/v1/auctions/auction-1/images", "/api/v1/auctions/auction-1/images",
    ]);
  });

  it.each(["ACTIVE", "ENDED"] as const)("keeps the %s snapshot public and authenticates the private action", async (status) => {
    const request = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(Response.json(status === "ACTIVE" ? detail : sold))
      .mockResolvedValueOnce(Response.json(status === "ACTIVE" ? { bidRequestId: "bid-1", status: "RECEIVED" }
        : { auctionId: "auction-1", outcome: "WON" }));
    vi.stubGlobal("fetch", request);
    render(<AuctionDetailPage {...baseProps} apiBaseUrl="https://api.example.test" wsBaseUrl="wss://api.example.test"
      cognitoAccess={{ token: () => "access-token", unauthorized: vi.fn() }} />);
    if (status === "ACTIVE") {
      fireEvent.change(await screen.findByLabelText("입찰 금액"), { target: { value: "24000" } });
      fireEvent.click(screen.getByRole("button", { name: "입찰 내용 확인" }));
      fireEvent.click(screen.getByRole("button", { name: "입찰 요청" }));
      expect(await screen.findByText(/입찰 요청을 접수했습니다/)).toBeVisible();
    } else {
      expect(await screen.findByText("내가 낙찰받았습니다.")).toBeVisible();
    }
    expect(request).toHaveBeenCalledTimes(2);
    const [publicUrl, publicInit] = request.mock.calls[0]!;
    const [privateUrl, privateInit] = request.mock.calls[1]!;
    expect(publicUrl).toBe("https://api.example.test/api/v1/auctions/auction-1");
    expect(privateUrl).toBe(`https://api.example.test${status === "ACTIVE" ? "/api/v1/auctions/auction-1/bid-requests" : outcomePath}`);
    expect(new Headers(publicInit?.headers).get("Authorization")).toBeNull();
    expect(new Headers(privateInit?.headers).get("Authorization")).toBe("Bearer access-token");
  });

  it("renders the PostgreSQL snapshot after its loading state", async () => {
    const client: ApiClient = { get: async <T,>() => detail as T, post: async <T,>() => detail as T };
    render(<AuctionDetailPage auctionId="auction-1" apiBaseUrl="https://api" wsBaseUrl="wss://api" client={client} />);
    expect(screen.getByRole("status")).toHaveTextContent("불러오는 중");
    expect(await screen.findByRole("heading", { name: "카메라" })).toBeInTheDocument();
    const info = within(screen.getByRole("region", { name: "경매 정보" }));
    expect(info.getByText("21,000원")).toBeVisible();
    expect(info.getByText("진행 중")).toHaveClass("ui-badge");
    expect(info.getByText(/2030/).closest("time")).toHaveAttribute("datetime", detail.endsAt);
    expect(info.getByRole("link", { name: "로그인하고 입찰하기" })).toBeVisible();
    expect(screen.getByRole("region", { name: "출품 사진" })).toHaveTextContent("사진 없음");
  });

  it("shows a distinct not-found state", async () => {
    const client: ApiClient = { get: async () => { throw new ApiError(404); }, post: async () => { throw new ApiError(404); } };
    render(<AuctionDetailPage auctionId="missing" apiBaseUrl="https://api" wsBaseUrl="wss://api" client={client} />);
    await waitFor(() => expect(screen.getByRole("heading", { name: "경매를 찾을 수 없습니다" })).toBeInTheDocument());
  });

  it("does not load private results for anonymous viewers or auctions that are not sold", async () => {
    for (const [snapshot, actorId] of [[sold, undefined], [detail, "bidder-a"], [{ ...sold, outcome: "UNSOLD" }, "bidder-a"]] as const) {
      const get = vi.fn().mockResolvedValue(snapshot);
      const view = render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} cognitoAccess={actorId ? fixtureAccess(actorId) : undefined} />);
      const page = within(view.container);
      expect(await page.findByRole("heading", { name: "카메라" })).toBeVisible();
      expect(page.queryByRole("region", { name: "본인 입찰 결과" })).not.toBeInTheDocument();
      expect(get).toHaveBeenCalledTimes(1);
      view.unmount();
    }
  });

  it("keeps the public price while a private request fails, then retries with the current actor", async () => {
    let rejectLookup!: (reason: unknown) => void;
    const firstResult = new Promise<unknown>((_, reject) => { rejectLookup = reject; });
    const outcome = vi.fn().mockReturnValueOnce(firstResult).mockRejectedValueOnce(new ApiError(401));
    const get = vi.fn((path: string, headers?: Record<string, string>) => path === outcomePath
      ? outcome(headers)
      : Promise.resolve(sold));
    const { container } = render(<AuctionDetailPage {...baseProps} client={{ get, post: vi.fn() }} cognitoAccess={fixtureAccess("bidder-a")} />);
    const page = within(container);

    // Loading can render before the effect subscribes to the request promise.
    await waitFor(() => expect(outcome).toHaveBeenCalledTimes(1));
    expect(page.getByText("본인 결과를 조회하고 있습니다.")).toBeVisible();
    await act(async () => { rejectLookup(new ApiError(503)); });
    expect(await page.findByRole("alert")).toHaveTextContent("본인 결과를 불러오지 못했습니다.");
    const publicResult = within(page.getByRole("region", { name: "공개 경매 결과" }));
    expect(publicResult.getByText("낙찰 · 21,000원")).toBeVisible();
    expect(publicResult.queryByText("본인 결과를 불러오지 못했습니다.")).not.toBeInTheDocument();
    fireEvent.click(page.getByRole("button", { name: "본인 결과 재조회" }));
    expect(await page.findByRole("link", { name: "다시 로그인" })).toHaveAttribute("href", "/login");
    expect(outcome.mock.calls).toEqual([
      [undefined],
      [undefined],
    ]);
  });

  it("ignores a private result from a previous actor or auction", async () => {
    let resolveOld: (value: unknown) => void = () => {};
    const oldResult = new Promise(resolve => { resolveOld = resolve; });
    let privateReads = 0;
    const get = vi.fn((path: string) => {
      if (path === outcomePath) {
        return privateReads++ === 0 ? oldResult
          : Promise.resolve({ auctionId: "auction-1", outcome: "LOST" });
      }
      if (path === "/api/v1/me/auctions/auction-2/outcome") {
        return Promise.resolve({ auctionId: "auction-2", outcome: "NOT_PARTICIPATED" });
      }
      return Promise.resolve(path.endsWith("auction-2") ? { ...sold, auctionId: "auction-2" } : sold);
    });
    const client: ApiClient = { get: <T,>(path: string) => get(path) as Promise<T>, post: vi.fn() };
    const { container, rerender } = render(<AuctionDetailPage {...baseProps} client={client} cognitoAccess={fixtureAccess("bidder-a")} />);
    const page = within(container);

    expect(await page.findByText("본인 결과를 조회하고 있습니다.")).toBeVisible();
    rerender(<AuctionDetailPage {...baseProps} client={client} cognitoAccess={fixtureAccess("bidder-b")} />);
    expect(await page.findByText("패찰했습니다.")).toBeVisible();
    await act(async () => { resolveOld({ auctionId: "auction-1", outcome: "WON" }); });
    expect(page.queryByText("내가 낙찰받았습니다.")).not.toBeInTheDocument();

    rerender(<AuctionDetailPage {...baseProps} auctionId="auction-2" client={client} cognitoAccess={fixtureAccess("bidder-b")} />);
    expect(page.queryByText("패찰했습니다.")).not.toBeInTheDocument();
    expect(await page.findByText("승인된 입찰 내역이 없습니다.")).toBeVisible();
  });
});
