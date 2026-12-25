import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { auctionPhoto } from "../e2e-fixtures/auction-photo";
import { auctionRevision, catalogRevisionCounts, withAuctionVersionConflict } from "../e2e-fixtures/split-revision-conflict";
import { parseBidResultMessage } from "../src/features/auction-realtime/auction-realtime-client";
import { mockNativeCognito, nativeTokens, submitNativeLogin } from "../e2e-fixtures/native-cognito";

const web = "http://localhost:15700";
const api = "https://localhost:18443";
const runtime = "http://127.0.0.1:18085";
const oidc = "http://127.0.0.1:18204";
const clientId = "browserTest";
type TestAccount = { subject: string; token: string };

test.skip(process.env.BIDFLOW_ACTIVITY_E2E !== "1", "Requires the isolated local activity fixture.");

async function login(page: Page, account: TestAccount) {
  const tokens = nativeTokens(clientId, account.subject);
  await mockNativeCognito(page, clientId, tokens);
  // The browser SDK expects a Cognito issuer. The local Spring runtime validates a separate
  // fixture-signed token for the same subject against its loopback-only issuer.
  await page.route(api + "/**", async route => {
    const headers = await route.request().allHeaders();
    if (headers.authorization === "Bearer " + tokens.AccessToken) headers.authorization = "Bearer " + account.token;
    await route.continue({ headers });
  });
  await page.routeWebSocket("wss://localhost:18443/ws", browser => {
    const spring = browser.connectToServer();
    browser.onMessage(message => spring.send(typeof message === "string"
      ? message.replace("Authorization:Bearer " + tokens.AccessToken, "Authorization:Bearer " + account.token)
      : message));
  });
  await page.goto("/login");
  await submitNativeLogin(page);
  await expect(page).toHaveURL(web + "/");
}

async function registerProfile(page: Page, nickname: string) {
  await page.getByRole("link", { name: "마이페이지" }).click();
  await section(page, "계정 설정");
  const input = page.getByRole("textbox", { name: "닉네임" });
  await expect(input).toBeVisible();
  if (await input.inputValue()) return;
  await input.fill(nickname);
  await page.getByRole("button", { name: "프로필 등록" }).click();
  await expect(page.getByText("프로필을 저장했습니다.")).toBeVisible();
}

async function section(page: Page, name: string) {
  await page.getByRole("navigation", { name: "마이페이지 메뉴" }).getByRole("link", { name, exact: true }).click();
}

async function setClock(request: APIRequestContext, account: TestAccount, instant: string) {
  const response = await request.post(runtime + "/api/internal/e2e/clock", {
    headers: { Authorization: "Bearer " + account.token }, data: { instant },
  });
  expect(response.status()).toBe(204);
}

function activitySchedule(hour: string) {
  return { start: `2030-01-01T${hour}:10`, end: `2030-01-01T${hour}:30` };
}

async function submitListing(page: Page, title: string, schedule: ReturnType<typeof activitySchedule>) {
  const reset = page.getByRole("button", { name: "새 상품 등록" });
  if (await reset.isVisible()) await reset.click();
  else await page.getByRole("link", { name: "상품 등록", exact: true }).click();
  await page.getByLabel("상품 제목").fill(title);
  await page.getByLabel("상품 설명").fill("두 계정에서 출품과 낙찰을 확인하기 위한 테스트용 필름 카메라입니다.");
  await page.getByLabel("카테고리").selectOption("DIGITAL");
  await page.getByLabel("상품 상태").selectOption("GOOD");
  await page.getByLabel("시작가 (원)").fill("10000");
  await page.getByLabel("시작 시각 (UTC)").fill(schedule.start);
  await page.getByLabel("마감 시각 (UTC)").fill(schedule.end);
  await page.getByLabel("사진 추가").setInputFiles(auctionPhoto);
  await expect(page.getByText("업로드 완료")).toBeVisible({ timeout: 15_000 });
  const [response] = await Promise.all([
    page.waitForResponse(result => result.url() === api + "/api/v1/listings" && result.request().method() === "POST"),
    page.getByRole("button", { name: "상품 등록", exact: true }).click(),
  ]);
  return response;
}

async function registerAuction(page: Page, title: string, schedule = activitySchedule("12")) {
  const response = await submitListing(page, title, schedule);
  if (process.env.BIDFLOW_SPLIT_PRODUCT_EDIT === "1" || process.env.BIDFLOW_SPLIT_TRADE_START_MS) {
    expect(response.status()).toBe(202);
    expect(await response.json()).toMatchObject({ state: "PENDING" });
  }
  const link = page.getByRole("link", { name: "경매 상세 보기" });
  await expect(link).toHaveAttribute("href", /^\/auctions\/[a-f0-9-]{36}$/, { timeout: 15_000 });
  return (await link.getAttribute("href"))!.split("/").at(-1)!;
}

test("two accounts publish, bookmark, bid, and see only their own closing activity", async ({ browser, request }, testInfo) => {
  test.setTimeout(120_000);
  const tradeStart = process.env.BIDFLOW_SPLIT_TRADE_START_MS;
  const startsAt = tradeStart ? new Date(Number(tradeStart)) : new Date("2030-01-01T12:10:00Z");
  const endsAt = tradeStart
    ? new Date(Number(process.env.BIDFLOW_SPLIT_TRADE_END_MS))
    : new Date("2030-01-01T12:30:00Z");
  const confirmedAt = new Date(endsAt.getTime() + 2 * 60_000).toISOString();
  const schedule = { start: startsAt.toISOString().slice(0, 16), end: endsAt.toISOString().slice(0, 16) };
  const accounts = await request.get(oidc + "/accounts");
  await expect(accounts).toBeOK();
  const [seller, buyer, visitor]: [TestAccount, TestAccount, TestAccount] = await accounts.json();
  expect(seller.subject).not.toBe(buyer.subject);
  const sellerContext = await browser.newContext({ ignoreHTTPSErrors: true });
  const buyerContext = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 390, height: 844 } });
  try {
    const selling = await sellerContext.newPage();
    const bidding = await buyerContext.newPage();
    await setClock(request, seller, tradeStart ? new Date().toISOString() : "2030-01-01T12:00:00Z");
    await Promise.all([login(selling, seller), login(bidding, buyer)]);
    await Promise.all([registerProfile(selling, "통합검증 판매자"), registerProfile(bidding, "통합검증 구매자")]);
    await section(bidding, "내 입찰");
    await expect(bidding.getByText("아직 승인된 입찰이 없습니다.")).toBeVisible();
    await section(bidding, "관심 경매");
    await expect(bidding.getByText("아직 저장한 경매가 없습니다.")).toBeVisible();

    const title = "통합검증 필름 카메라 " + randomUUID().slice(0, 8);
    const auctionId = await registerAuction(selling, title, schedule);
    await setClock(request, seller, startsAt.toISOString());
    const search = new URLSearchParams({ q: title, sort: "RELEVANCE" });
    const searchUrl = (tradeStart ? "http://127.0.0.1:18087" : runtime) + "/api/v1/listings/search?" + search;
    const searchResults = async () => {
      const response = await request.get(searchUrl);
      return response.ok() ? (await response.json()).items : null;
    };
    await expect.poll(searchResults, { timeout: 15_000 }).toEqual(
      expect.arrayContaining([expect.objectContaining({ auctionId, status: "ACTIVE" })]),
    );

    await bidding.getByRole("navigation", { name: "주 메뉴" }).getByRole("link", { name: "경매" }).click();
    await bidding.getByRole("searchbox", { name: "검색어", exact: true }).fill(title);
    await bidding.getByRole("button", { name: "검색", exact: true }).click();
    const save = bidding.getByRole("button", { name: title + " 관심 경매 저장" });
    await expect(save).toBeEnabled();
    await save.focus();
    await bidding.keyboard.press("Space");
    await expect(bidding.getByRole("button", { name: title + " 관심 경매 해제" })).toHaveAttribute("aria-pressed", "true");
    await bidding.getByRole("link", { name: title, exact: true }).click();
    await expect(bidding.getByRole("button", { name: title + " 관심 경매 해제" })).toHaveAttribute("aria-pressed", "true");

    const product = bidding.getByRole("region", { name: "상품 정보" });
    await expect(product.getByText("디지털·가전")).toBeVisible();
    await expect(product.getByText("좋음")).toBeVisible();
    await expect(product.getByText("두 계정에서 출품과 낙찰을 확인하기 위한 테스트용 필름 카메라입니다.")).toBeVisible();
    await expect(bidding.getByText("최소 입찰가", { exact: true }).locator("..")).toHaveText(/11,000원/);
    await expect(bidding.getByText("승인 입찰 요청", { exact: true }).locator("..")).toHaveText(/0건/);
    await bidding.getByLabel("입찰 금액", { exact: true }).fill("12000");
    await bidding.getByRole("button", { name: "입찰 내용 확인" }).click();
    await bidding.getByRole("button", { name: "입찰 요청", exact: true }).click();
    await expect(bidding.getByText("입찰이 승인되었습니다. 이 요청 처리 당시 최고 입찰자였습니다.")).toBeVisible({ timeout: 15_000 });
    await expect(bidding.getByText("승인 입찰 요청", { exact: true }).locator("..")).toHaveText(/1건/);
    await expect(bidding.getByText("최소 입찰가", { exact: true }).locator("..")).toHaveText(/13,000원/);
    if (tradeStart) {
      await expect.poll(searchResults, { timeout: 20_000 }).toEqual(
        expect.arrayContaining([expect.objectContaining({ auctionId, currentPrice: 12000, status: "ACTIVE" })]),
      );
    }
    await setClock(request, seller, endsAt.toISOString());
    await expect(bidding.getByText("낙찰 · 12,000원", { exact: true })).toBeVisible({ timeout: 15_000 });
    await expect(bidding.getByText("내가 낙찰받았습니다.")).toBeVisible({ timeout: 15_000 });
    if (tradeStart) {
      await expect.poll(searchResults, { timeout: 20_000 }).toEqual([]);
    }
    await expect(bidding.getByRole("link", { name: "거래 확인" })).toHaveAttribute("href", "/me/trades/" + auctionId);

    await bidding.getByRole("link", { name: "마이페이지" }).click();
    await section(bidding, "낙찰 내역");
    const bid = bidding.getByRole("list", { name: "입찰한 경매" }).getByRole("listitem").filter({ hasText: title });
    await expect(bid.getByText("확정 낙찰가")).toBeVisible();
    await expect(bid.getByText("12,000원", { exact: true }).first()).toBeVisible();
    await section(bidding, "내 판매");
    await expect(bidding.getByText("아직 등록한 경매가 없습니다.")).toBeVisible();
    await section(bidding, "관심 경매");
    await bidding.getByRole("combobox", { name: "경매 상태" }).selectOption("SOLD");
    const bookmark = bidding.getByRole("list", { name: "저장한 경매" }).getByRole("listitem").filter({ hasText: title });
    await expect(bookmark.getByText("낙찰 확정", { exact: true })).toBeVisible();
    await expect(bookmark.getByText("12,000원", { exact: true })).toBeVisible();
    expect(await bidding.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);

    await selling.getByRole("link", { name: "마이페이지" }).click();
    await section(selling, "내 입찰");
    await expect(selling.getByText("아직 승인된 입찰이 없습니다.")).toBeVisible();
    await section(selling, "관심 경매");
    await expect(selling.getByText("아직 저장한 경매가 없습니다.")).toBeVisible();

    await selling.route(api + "/api/v1/me/sales", route => route.fulfill({
      status: 503, headers: { "access-control-allow-origin": web }, json: {},
    }), { times: 1 });
    await section(selling, "내 판매");
    await expect(selling.getByRole("alert")).toHaveText("등록한 경매 목록을 불러오지 못했습니다.");
    await selling.getByRole("button", { name: "다시 시도" }).click();
    await expect(selling.getByRole("list", { name: "등록한 경매" }).getByRole("link", { name: title, exact: true })).toBeVisible();
    await selling.getByRole("combobox", { name: "경매 상태" }).selectOption("SOLD");
    const sale = selling.getByRole("list", { name: "등록한 경매" }).getByRole("listitem").filter({ hasText: title });
    await expect(sale.getByText("낙찰 확정", { exact: true })).toBeVisible();
    await expect(sale.getByText("12,000원", { exact: true })).toBeVisible();
    await sale.getByRole("link", { name: title + " 상세 보기" }).click();
    await expect(selling.getByText("낙찰 · 12,000원", { exact: true })).toBeVisible();
    await expect(selling.getByText("승인된 입찰 내역이 없습니다.")).toBeVisible();

    const trade = runtime + "/api/v1/me/auctions/" + auctionId + "/trade";
    const auth = (account: TestAccount) => ({ Authorization: "Bearer " + account.token });
    expect((await request.get(trade)).status()).toBe(401);
    expect((await request.get(trade, { headers: auth(visitor) })).status()).toBe(404);
    expect((await request.patch(trade + "/confirmation", { headers: auth(visitor) })).status()).toBe(404);

    const received = async (account: TestAccount) => {
      const response = await request.get(runtime + "/api/v1/me/notifications", { headers: auth(account) });
      await expect(response).toBeOK();
      const { items } = await response.json();
      return items.filter((item: { auctionId: string; kind: string }) => item.auctionId === auctionId && item.kind === "TRADE_COMPLETED");
    };
    const history = runtime + "/api/v1/me/trades";
    expect((await request.get(history)).status()).toBe(401);
    expect(await (await request.get(history, { headers: auth(visitor) })).json()).toEqual({ items: [], nextCursor: null });

    const capture = async (page: Page, name: string) => {
      await page.setViewportSize({ width: 1360, height: 900 });
      await page.screenshot({ path: testInfo.outputPath(name + "-desktop.png"), fullPage: true });
      await page.setViewportSize({ width: 390, height: 844 });
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
      await page.screenshot({ path: testInfo.outputPath(name + "-mobile.png"), fullPage: true });
    };
    await selling.getByRole("link", { name: "마이페이지" }).click();
    await section(selling, "내 판매");
    await selling.getByRole("link", { name: title + " 거래 확인" }).click();
    await expect(selling.getByText("양쪽 확인 대기")).toBeVisible();
    await expect(selling.getByText("판매자 (나)")).toBeVisible();
    await selling.getByRole("button", { name: "거래 확인하기" }).click();
    await selling.getByRole("button", { name: "돌아가기", exact: true }).click();
    await expect(selling.getByText("양쪽 확인 대기")).toBeVisible();
    await selling.getByRole("button", { name: "거래 확인하기" }).click();
    await selling.getByRole("button", { name: "내 확인 제출" }).click();
    await expect(selling.getByText("상대 확인 대기")).toBeVisible();


    const waiting = await (await request.get(trade, { headers: auth(seller) })).json();
    expect(waiting).toMatchObject({ status: "AWAITING_OTHER", buyerConfirmedAt: null, completedAt: null, finalPrice: 12000 });
    const retry = await request.patch(trade + "/confirmation", { headers: auth(seller) });
    expect(await retry.json()).toMatchObject({ sellerConfirmedAt: waiting.sellerConfirmedAt, completedAt: null });
    expect(await received(seller)).toEqual([]);
    expect(await received(buyer)).toEqual([]);

    await selling.getByRole("link", { name: "거래 내역으로 돌아가기" }).click();
    await selling.getByLabel("거래 유형").selectOption("SELLER");
    await selling.getByLabel("거래 상태").selectOption("PENDING");
    const sellingTrade = selling.getByRole("list", { name: "거래 내역 목록" }).getByRole("listitem").filter({ hasText: title });
    await expect(sellingTrade.getByText("상대 확인 대기")).toBeVisible();
    await capture(selling, "618-trade-pending");
    await sellingTrade.getByRole("link", { name: title + " 거래 상세" }).click();


    await section(bidding, "낙찰 내역");
    await bidding.getByRole("link", { name: title + " 거래 확인" }).click();
    await expect(bidding.getByText("내 확인 필요")).toBeVisible();
    await expect(bidding.getByText("낙찰자 (나)")).toBeVisible();
    await setClock(request, seller, confirmedAt);
    await bidding.getByRole("button", { name: "거래 확인하기" }).click();
    await bidding.getByRole("button", { name: "내 확인 제출" }).click();
    await expect(bidding.getByText("거래 완료", { exact: true })).toBeVisible();


    await selling.getByRole("button", { name: "상태 새로고침" }).click();
    await expect(selling.getByText("거래 완료", { exact: true })).toBeVisible();
    const complete = await (await request.get(trade, { headers: auth(buyer) })).json();
    expect(complete).toMatchObject({ status: "COMPLETED", finalPrice: 12000, sellerConfirmedAt: waiting.sellerConfirmedAt });
    expect(complete.buyerConfirmedAt).toBeTruthy();
    expect(Date.parse(complete.completedAt)).toBe(Date.parse(confirmedAt));
    const repeated = await request.patch(trade + "/confirmation", { headers: auth(buyer) });
    expect(await repeated.json()).toEqual(complete);
    expect(await (await request.get(runtime + "/api/v1/auctions/" + auctionId)).json())
      .toMatchObject({ outcome: "SOLD", finalPrice: 12000, status: "ENDED" });
    for (const actor of [seller, buyer]) {
      const notices = await received(actor);
      expect(notices).toHaveLength(1);
      expect(notices[0]).toMatchObject({ occurredAt: complete.completedAt, readAt: null });
    }
    expect(await received(visitor)).toEqual([]);
    await selling.getByRole("link", { name: "거래 내역으로 돌아가기" }).click();
    await selling.getByLabel("거래 유형").selectOption("SELLER");
    await selling.getByLabel("거래 상태").selectOption("COMPLETED");
    await expect(sellingTrade.getByText("거래 완료", { exact: true })).toBeVisible();
    await bidding.getByRole("link", { name: "거래 내역으로 돌아가기" }).click();
    await bidding.getByLabel("거래 유형").selectOption("SELLER");
    await expect(bidding.getByText("선택한 조건에 해당하는 거래가 없습니다.")).toBeVisible();
    await bidding.getByLabel("거래 유형").selectOption("BUYER");
    await bidding.getByLabel("거래 상태").selectOption("COMPLETED");
    const buyingTrade = bidding.getByRole("list", { name: "거래 내역 목록" }).getByRole("listitem").filter({ hasText: title });
    await expect(buyingTrade.getByText("거래 완료", { exact: true })).toBeVisible();
    await expect(buyingTrade.getByText("12,000원", { exact: true })).toBeVisible();
    await expect(buyingTrade.getByText("거래 완료 시각")).toBeVisible();
    await capture(bidding, "618-trade-completed");

    await section(bidding, "경매 알림");
    const completion = bidding.getByRole("listitem").filter({ hasText: "양쪽이 확인해 거래가 완료되었습니다" });
    await expect(completion.getByRole("link", { name: title })).toHaveAttribute("href", "/me/trades/" + auctionId);
    await capture(bidding, "618-trade-notification");
    await completion.getByRole("link", { name: title }).click();
    await expect(bidding.getByText("거래 완료", { exact: true })).toBeVisible();
    await expect.poll(async () => (await received(buyer))[0]?.readAt).toBeTruthy();

  } finally {
    await Promise.all([sellerContext.close(), buyerContext.close()]);
  }
});

test("seller edits and cancels scheduled auctions, then relists an unsold product", async ({ browser, request }, testInfo) => {
  test.setTimeout(120_000);
  const accounts = await request.get(oidc + "/accounts");
  await expect(accounts).toBeOK();
  const [seller, buyer]: [TestAccount, TestAccount] = await accounts.json();
  const sellerContext = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1360, height: 900 } });
  const buyerContext = await browser.newContext({ ignoreHTTPSErrors: true });
  const requestHeaders = (account: TestAccount) => ({ Authorization: "Bearer " + account.token });
  const endpoint = (id: string) => runtime + "/api/v1/me/sales/" + id;
  const publicDetail = async (id: string) => (await request.get(runtime + "/api/v1/auctions/" + id)).json();
  const capture = async (page: Page, name: string) => {
    await page.screenshot({ path: testInfo.outputPath(name + "-desktop.png") });
    await page.setViewportSize({ width: 390, height: 844 });
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
    await page.screenshot({ path: testInfo.outputPath(name + "-mobile.png"), fullPage: true });
    await page.setViewportSize({ width: 1360, height: 900 });
  };

  try {
    const selling = await sellerContext.newPage();
    const bidding = await buyerContext.newPage();
    await setClock(request, seller, "2030-01-01T13:00:00Z");
    await Promise.all([login(selling, seller), login(bidding, buyer)]);
    await Promise.all([registerProfile(selling, "판매 관리 검증"), registerProfile(bidding, "구매자 접근 검증")]);
    const editedTitle = "올림푸스 필름 카메라";
    const cancelledTitle = "휴대용 CD 플레이어";
    const edited = await registerAuction(selling, editedTitle, activitySchedule("13"));
    const cancelled = await registerAuction(selling, cancelledTitle, activitySchedule("13"));
    const scheduled = await (await request.get(endpoint(edited), { headers: requestHeaders(seller) })).json();
    expect(scheduled).toEqual({
      title: editedTitle, startingPrice: 10000, startsAt: "2030-01-01T13:10:00Z", endsAt: "2030-01-01T13:30:00Z",
      version: expect.any(Number), editable: true,
    });
    const changes = { version: scheduled.version, startingPrice: 17000,
      startsAt: "2030-01-01T13:20:00Z", endsAt: "2030-01-01T13:40:00Z" };

    const invalidTerms = await request.patch(endpoint(edited), {
      headers: requestHeaders(seller), data: { ...changes, startsAt: null },
    });
    expect(invalidTerms.status()).toBe(400);
    expect(await invalidTerms.json()).toEqual({ code: "INVALID_AUCTION_TERMS" });
    expect((await request.get(endpoint(edited), { headers: requestHeaders(buyer) })).status()).toBe(404);
    expect((await request.patch(endpoint(edited), { headers: requestHeaders(buyer), data: changes })).status()).toBe(404);
    expect((await request.patch(endpoint(edited) + "/cancel", {
      headers: requestHeaders(buyer), data: { version: scheduled.version },
    })).status()).toBe(404);

    await selling.getByRole("link", { name: "마이페이지" }).click();
    await section(selling, "내 판매");
    await selling.getByRole("combobox", { name: "경매 상태" }).selectOption("SCHEDULED");
    await expect(selling.getByRole("link", { name: editedTitle + " 수정·취소" })).toBeVisible();
    await capture(selling, "01-sales");
    await selling.getByRole("link", { name: editedTitle + " 수정·취소" }).click();
    await expect(selling.getByRole("heading", { name: "경매 수정·취소" })).toBeVisible();
    await selling.getByLabel("시작가 (원)").fill(String(changes.startingPrice));
    await selling.getByLabel("시작 시각 (UTC)").fill("2030-01-01T13:20");
    await selling.getByLabel("마감 시각 (UTC)").fill("2030-01-01T13:40");
    await capture(selling, "02-edit");
    const [savedSchedule] = await Promise.all([
      selling.waitForResponse((response) => response.request().method() === "PATCH"
        && response.url().endsWith("/me/sales/" + edited)),
      selling.getByRole("button", { name: "변경 저장" }).click(),
    ]);
    expect(savedSchedule.status()).toBe(204);
    await expect(selling).toHaveURL(/\/me\/sales\?state=SCHEDULED$/);
    expect(await publicDetail(edited)).toMatchObject({
      startingPrice: 17000, currentPrice: 17000, startsAt: changes.startsAt, endsAt: changes.endsAt, auctionVersion: scheduled.version + 1,
    });
    const stale = await request.patch(endpoint(edited), { headers: requestHeaders(seller), data: changes });
    expect(stale.status()).toBe(409);
    expect(await stale.json()).toEqual({ code: "AUCTION_VERSION_MISMATCH" });

    const description = "렌즈와 스트랩을 포함한 필름 카메라입니다. 셔터와 이송 레버를 확인했습니다.";
    const imageEndpoint = runtime + "/api/v1/auctions/" + edited + "/images";
    const originalIds = (await (await request.get(imageEndpoint)).json()).imageIds;
    const productChanges = { version: scheduled.version + 1, description, images: [{ imageId: originalIds[0] }] };
    expect((await request.patch(endpoint(edited) + "/product", {
      headers: requestHeaders(buyer), data: productChanges,
    })).status()).toBe(404);
    expect((await request.patch(endpoint(edited) + "/product", {
      headers: requestHeaders(seller), data: { ...productChanges, images: [{ uploadId: randomUUID() }] },
    })).status()).toBe(400);
    await selling.getByRole("link", { name: editedTitle + " 수정·취소" }).click();
    await selling.getByRole("link", { name: "상품 설명·사진 편집" }).click();
    await selling.getByLabel("공개 상품 설명").fill(description);
    await selling.getByLabel(/상품 사진 \(/).setInputFiles(auctionPhoto);
    await selling.getByRole("button", { name: "사진 2 앞으로" }).click();
    await capture(selling, "611-product-edit");
    await selling.getByRole("button", { name: "상품 정보 저장" }).click();
    await expect(selling).toHaveURL(/\/me\/sales\?state=SCHEDULED$/, { timeout: 15_000 });
    expect(await publicDetail(edited)).toMatchObject({ product: { description }, auctionVersion: scheduled.version + 2 });
    const editedIds = (await (await request.get(imageEndpoint)).json()).imageIds;
    expect(editedIds).toHaveLength(2);
    expect(editedIds[1]).toBe(originalIds[0]);
    const product = await request.get(endpoint(edited) + "/product", { headers: requestHeaders(seller) });
    expect(product.status()).toBe(200);
    expect(await product.json()).toEqual({ version: scheduled.version + 2, description, imageIds: editedIds });
    const thumbnail = await request.get(imageEndpoint + "/thumbnail", { maxRedirects: 0 });
    const firstImage = await request.get(imageEndpoint + "/" + editedIds[0], { maxRedirects: 0 });
    expect(thumbnail.status()).toBe(307);
    expect(firstImage.status()).toBe(307);
    expect(new URL(thumbnail.headers().location).pathname).toBe(new URL(firstImage.headers().location).pathname);

    expect((await request.patch(endpoint(edited) + "/product", {
      headers: requestHeaders(seller), data: productChanges,
    })).status()).toBe(409);

    await selling.getByRole("link", { name: cancelledTitle + " 수정·취소" }).click();
    const cancelVersion = (await (await request.get(endpoint(cancelled), { headers: requestHeaders(seller) })).json()).version;
    await selling.getByRole("button", { name: "경매 취소", exact: true }).click();
    await selling.getByRole("button", { name: "돌아가기" }).click();
    expect((await publicDetail(cancelled)).status).toBe("SCHEDULED");
    await selling.getByRole("button", { name: "경매 취소", exact: true }).click();
    await capture(selling, "03-cancel");
    await selling.getByRole("button", { name: "경매 취소 확인" }).click();
    await expect(selling).toHaveURL(/\/me\/sales\?state=CANCELLED$/);
    await expect(selling.getByRole("link", { name: cancelledTitle, exact: true })).toBeVisible();
    expect((await request.patch(endpoint(cancelled) + "/cancel", {
      headers: requestHeaders(seller), data: { version: cancelVersion },
    })).status()).toBe(204);
    expect(await publicDetail(cancelled)).toMatchObject({ status: "CANCELLED", auctionVersion: cancelVersion + 1 });

    await bidding.getByRole("navigation", { name: "주 메뉴" }).getByRole("link", { name: "경매" }).click();
    const editedSearch = new URLSearchParams({ q: editedTitle, sort: "RELEVANCE" });
    await expect.poll(async () => {
      const response = await request.get(runtime + "/api/v1/listings/search?" + editedSearch);
      return response.ok() && (await response.json()).items.some((item: { auctionId: string }) => item.auctionId === edited);
    }, { timeout: 15_000 }).toBe(true);
    await bidding.getByRole("searchbox", { name: "검색어", exact: true }).fill(editedTitle);
    await bidding.getByRole("button", { name: "검색", exact: true }).click();
    await bidding.getByRole("link", { name: editedTitle, exact: true }).click();
    await bidding.getByRole("button", { name: editedTitle + " 관심 경매 저장" }).click();
    await expect(bidding.getByRole("button", { name: editedTitle + " 관심 경매 해제" })).toBeVisible();
    await setClock(request, seller, "2030-01-01T13:10:00Z");
    const earlyBid = await request.post(runtime + "/api/v1/auctions/" + edited + "/bid-requests", {
      headers: { ...requestHeaders(buyer), "Idempotency-Key": randomUUID() },
      data: { bidKind: "DIRECT", amount: 20000 },
    });
    expect(earlyBid.status()).toBe(202);
    const { bidRequestId } = await earlyBid.json();
    await expect.poll(async () => {
      const response = await request.get(runtime + "/api/v1/bid-requests/" + bidRequestId, { headers: requestHeaders(buyer) });
      return response.ok() ? response.json() : null;
    }).toMatchObject({ status: "REJECTED", reason: "AUCTION_NOT_STARTED" });
    await setClock(request, seller, changes.startsAt);
    const late = await request.patch(endpoint(edited) + "/cancel", {
      headers: requestHeaders(seller), data: { version: scheduled.version + 1 },
    });
    expect(late.status()).toBe(409);
    expect(await late.json()).toEqual({ code: "AUCTION_NOT_EDITABLE" });
    const lateEdit = await request.patch(endpoint(edited), {
      headers: requestHeaders(seller), data: { ...changes, version: scheduled.version + 1 },
    });
    expect(await lateEdit.json()).toEqual({ code: "AUCTION_NOT_EDITABLE" });

    expect((await request.patch(endpoint(edited) + "/product", {
      headers: requestHeaders(seller), data: { ...productChanges, version: scheduled.version + 2 },
    })).status()).toBe(409);

    await setClock(request, seller, changes.endsAt);
    await expect.poll(async () => (await publicDetail(edited)).outcome).toBe("UNSOLD");
    const unsoldTrade = runtime + "/api/v1/me/auctions/" + edited + "/trade";
    expect((await request.get(unsoldTrade, { headers: requestHeaders(seller) })).status()).toBe(404);
    expect((await request.patch(unsoldTrade + "/confirmation", { headers: requestHeaders(seller) })).status()).toBe(404);
    expect((await request.get(endpoint(edited) + "/relist", { headers: requestHeaders(buyer) })).status()).toBe(404);
    const blockedRelist = await request.get(endpoint(cancelled) + "/relist", { headers: requestHeaders(seller) });
    expect(blockedRelist.status()).toBe(409);
    expect(await blockedRelist.json()).toEqual({ code: "AUCTION_NOT_UNSOLD" });
    const relist = await request.get(endpoint(edited) + "/relist", { headers: requestHeaders(seller) });
    expect(relist.status()).toBe(200);
    expect(await relist.json()).toEqual({
      title: editedTitle, description, categoryId: "DIGITAL", conditionGrade: "GOOD", imageIds: editedIds,
    });
    await selling.getByRole("combobox", { name: "경매 상태" }).selectOption("UNSOLD");
    await expect(selling.getByRole("link", { name: editedTitle + " 재등록" })).toBeVisible();
    await selling.getByRole("link", { name: editedTitle + " 재등록" }).click();
    await expect(selling.getByRole("heading", { name: "유찰 경매 재등록" })).toBeVisible();
    await expect(selling.getByLabel("상품 제목")).toHaveValue(editedTitle);
    await expect(selling.getByLabel("상품 설명")).toHaveValue(description);
    await expect(selling.getByLabel("카테고리")).toHaveValue("DIGITAL");
    await expect(selling.getByLabel("상품 상태")).toHaveValue("GOOD");
    await expect(selling.getByLabel("시작가 (원)")).toHaveValue("");
    await expect(selling.getByLabel("시작 시각 (UTC)")).toHaveValue("");
    await selling.getByLabel("상품 제목").fill(editedTitle + " 재출품");
    await selling.getByLabel("시작가 (원)").fill("15000");
    await selling.getByLabel("시작 시각 (UTC)").fill("2030-01-01T14:00");
    await selling.getByLabel("마감 시각 (UTC)").fill("2030-01-01T14:40");
    expect((await request.post(endpoint(edited) + "/relist/images/" + editedIds[0], {
      headers: requestHeaders(buyer), data: {},
    })).status()).toBe(404);
    const [copied] = await Promise.all([
      selling.waitForResponse((response) => response.request().method() === "POST"
        && response.url().endsWith("/me/sales/" + edited + "/relist/images/" + editedIds[0])),
      selling.getByRole("button", { name: "이전 사진 1 가져오기" }).click(),
    ]);
    expect(copied.status()).toBe(200);
    expect(await copied.json()).toEqual({
      uploadId: expect.stringMatching(/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/),
    });
    await expect(selling.getByText("업로드 완료")).toBeVisible({ timeout: 15_000 });
    await capture(selling, "611-relist-photos");
    await selling.getByRole("button", { name: "상품 등록", exact: true }).click();
    const link = selling.getByRole("link", { name: "경매 상세 보기" });
    await expect(link).toHaveAttribute("href", /^\/auctions\/[a-f0-9-]{36}$/, { timeout: 15_000 });
    const relisted = (await link.getAttribute("href"))!.split("/").at(-1)!;
    expect(relisted).not.toBe(edited);
    expect(await publicDetail(relisted)).toMatchObject({ title: editedTitle + " 재출품", startingPrice: 15000,
      status: "SCHEDULED", acceptedBidCount: 0 });
    const copiedIds = (await (await request.get(runtime + "/api/v1/auctions/" + relisted + "/images")).json()).imageIds;
    expect(copiedIds).toHaveLength(1);
    expect(editedIds).not.toContain(copiedIds[0]);
    expect((await (await request.get(imageEndpoint)).json()).imageIds).toEqual(editedIds);
    expect(await publicDetail(edited)).toMatchObject({ title: editedTitle, startingPrice: 17000,
      outcome: "UNSOLD", acceptedBidCount: 0 });
    await bidding.getByRole("link", { name: "마이페이지" }).click();
    await section(bidding, "관심 경매");
    await bidding.getByRole("combobox", { name: "경매 상태" }).selectOption("UNSOLD");
    await expect(bidding.getByRole("link", { name: editedTitle, exact: true })).toHaveAttribute("href", "/auctions/" + edited);
    const types = async (account: TestAccount) => {
      const response = await request.get(runtime + "/api/v1/me/notifications", { headers: requestHeaders(account) });
      return response.ok() ? (await response.json()).items.filter((item: { auctionId: string }) => item.auctionId === edited)
        .map((item: { kind: string }) => item.kind) : [];
    };
    await expect.poll(() => types(buyer)).toEqual(["WATCH_UNSOLD"]);
    await expect.poll(() => types(seller)).toEqual(["UNSOLD"]);

  } finally {
    await Promise.all([sellerContext.close(), buyerContext.close()]);
  }
});

test("auction notifications separate participants from watchers and persist read status", async ({ browser, request }, testInfo) => {
  test.setTimeout(120_000);
  const accounts = await request.get(oidc + "/accounts");
  await expect(accounts).toBeOK();
  const [seller, firstBidder, winner, watcher]: TestAccount[] = await accounts.json();
  const headers = (actor: TestAccount) => ({ Authorization: "Bearer " + actor.token });
  const inbox = runtime + "/api/v1/me/notifications";
  const load = async (actor: TestAccount) => {
    const response = await request.get(inbox, { headers: headers(actor) });
    await expect(response).toBeOK();
    return (await response.json()).items as Array<{ id: string; kind: string; readAt: string | null }>;
  };
  const sellerContext = await browser.newContext({ ignoreHTTPSErrors: true });
  const bidderContext = await browser.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1360, height: 900 } });
  try {
    const selling = await sellerContext.newPage();
    const first = await bidderContext.newPage();
    await setClock(request, seller, "2030-01-01T15:00:00Z");
    await Promise.all([login(selling, seller), login(first, firstBidder)]);
    await Promise.all([registerProfile(selling, "알림 검증 판매자"), registerProfile(first, "첫 입찰자")]);
    const profile = await request.post(runtime + "/api/v1/me/profile", {
      headers: headers(winner), data: { nickname: "낙찰 검증 계정" },
    });
    expect(profile.status()).toBe(201);
    const title = "필름 카메라 렌즈 세트";
    const auction = await registerAuction(selling, title, activitySchedule("15"));
    for (const actor of [firstBidder, watcher]) {
      const saved = await request.patch(runtime + "/api/v1/me/watchlist/" + auction, { headers: headers(actor), data: { saved: true } });
      expect(saved.status()).toBe(200);
    }
    await setClock(request, seller, "2030-01-01T15:10:00Z");
    const bid = async (actor: TestAccount, amount: number) => {
      const response = await request.post(runtime + "/api/v1/auctions/" + auction + "/bid-requests", {
        headers: { ...headers(actor), "Idempotency-Key": randomUUID() }, data: { bidKind: "DIRECT", amount },
      });
      expect(response.status()).toBe(202);
      const { bidRequestId } = await response.json();
      await expect.poll(async () => {
        const result = await request.get(runtime + "/api/v1/bid-requests/" + bidRequestId, { headers: headers(actor) });
        return result.ok() ? (await result.json()).status : null;
      }, { timeout: 15_000 }).toBe("ACCEPTED");
    };
    await bid(firstBidder, 11000);
    await setClock(request, seller, "2030-01-01T15:29:00Z");
    await bid(winner, 12000);
    await expect.poll(async () => (await load(firstBidder)).map(item => item.kind).sort()).toEqual(["EXTENDED", "OUTBID"]);
    await setClock(request, seller, "2030-01-01T15:35:00Z");
    await expect.poll(async () => (await load(winner)).map(item => item.kind)).toEqual(["WON"]);
    await expect.poll(async () => (await load(watcher)).map(item => item.kind)).toEqual(["WATCH_SOLD", "EXTENDED"]);
    await expect.poll(async () => (await load(seller)).map(item => item.kind)).toEqual(["SOLD"]);
    await expect.poll(async () => (await load(firstBidder)).map(item => item.kind).sort()).toEqual(["EXTENDED", "LOST", "OUTBID"]);
    const lostTrade = runtime + "/api/v1/me/auctions/" + auction + "/trade";
    expect((await request.get(lostTrade, { headers: headers(firstBidder) })).status()).toBe(404);
    expect((await request.patch(lostTrade + "/confirmation", { headers: headers(firstBidder) })).status()).toBe(404);

    await first.getByRole("navigation", { name: "주 메뉴" }).getByRole("link", { name: /^알림/ }).click();
    await expect(first.getByRole("heading", { name: "경매 알림" })).toBeVisible();
    const rows = first.getByRole("list", { name: "경매 알림 목록" });
    await expect(rows.getByRole("listitem")).toHaveCount(3);
    await expect(rows.getByText("내 입찰이 패찰되었습니다")).toBeVisible();
    const outbid = rows.getByRole("listitem").filter({ hasText: "다른 입찰자가 내 입찰가를 앞섰습니다" });
    await expect(outbid.getByRole("link", { name: title })).toHaveAttribute("href", "/auctions/" + auction);
    const outbidId = (await load(firstBidder)).find(item => item.kind === "OUTBID")!.id;
    expect((await request.patch(inbox + "/" + outbidId + "/read", { headers: headers(watcher) })).status()).toBe(404);
    await outbid.getByRole("button", { name: /읽음으로 표시/ }).click();
    await expect(outbid.getByText("읽음", { exact: true })).toBeVisible();
    const before = (await load(firstBidder)).find(item => item.id === outbidId)?.readAt;
    expect(before).toBeTruthy();
    expect((await request.patch(inbox + "/" + outbidId + "/read", { headers: headers(firstBidder) })).status()).toBe(204);
    expect((await load(firstBidder)).find(item => item.id === outbidId)?.readAt).toBe(before);

    await first.getByRole("button", { name: "새로고침" }).click();
    await expect(outbid.getByText("읽음", { exact: true })).toBeVisible();
    await first.screenshot({ path: testInfo.outputPath("614-inbox-desktop.png"), fullPage: true });
    await first.setViewportSize({ width: 390, height: 844 });
    expect(await first.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
    await first.screenshot({ path: testInfo.outputPath("614-inbox-mobile.png"), fullPage: true });
  } finally {
    await Promise.all([sellerContext.close(), bidderContext.close()]);
  }
});

test("seller edits Catalog product details and photos across split services", async ({ browser, request }) => {
  test.skip(process.env.BIDFLOW_SPLIT_PRODUCT_EDIT !== "1", "Requires the split-service activity fixture.");
  const accounts = await request.get(oidc + "/accounts");
  await expect(accounts).toBeOK();
  const [seller, buyer]: [TestAccount, TestAccount] = await accounts.json();
  const sellerContext = await browser.newContext({ ignoreHTTPSErrors: true });
  const buyerContext = await browser.newContext({ ignoreHTTPSErrors: true });

  try {
    const retirement = await request.get(runtime + "/internal/v1/listing-cutover/retirement");
    expect(retirement.status()).toBe(401);
    const selling = await sellerContext.newPage();
    const buying = await buyerContext.newPage();
    await Promise.all([login(selling, seller), login(buying, buyer)]);
    await registerProfile(selling, "분리 출품 검증");
    const now = Date.now();
    await setClock(request, seller, new Date(now).toISOString());
    const title = "분리 서비스 수정 카메라 " + randomUUID().slice(0, 8);
    const id = await registerAuction(selling, title, {
      start: new Date(now + 30 * 60_000).toISOString().slice(0, 16),
      end: new Date(now + 60 * 60_000).toISOString().slice(0, 16),
    });

    const query = new URLSearchParams({ q: title });
    await expect.poll(async () => {
      const response = await request.get("http://127.0.0.1:18087/api/v1/listings/search?" + query);
      return response.ok() && (await response.json()).items.some((item: { auctionId: string }) => item.auctionId === id);
    }, { timeout: 20_000 }).toBe(true);

    await buying.getByRole("navigation", { name: "주 메뉴" }).getByRole("link", { name: "경매" }).click();
    await buying.getByRole("searchbox", { name: "검색어", exact: true }).fill(title);
    await buying.getByRole("button", { name: "검색", exact: true }).click();
    await buying.getByRole("link", { name: title, exact: true }).click();
    await expect(buying).toHaveURL(web + "/auctions/" + id);

    const catalogProduct = "http://127.0.0.1:18086/internal/v1/auctions/" + id + "/product";
    const publicAuction = runtime + "/api/v1/auctions/" + id;
    const before = await request.get(publicAuction);
    const originalCatalog = await request.get(catalogProduct);
    const originalImages = await request.get(publicAuction + "/images");
    await expect(before).toBeOK();
    await expect(originalCatalog).toBeOK();
    await expect(originalImages).toBeOK();
    const original = await before.json();
    const originalProduct = await originalCatalog.json();
    const { imageIds: [originalId] } = await originalImages.json();
    expect(originalId).toBeTruthy();
    expect(original.product).toEqual(originalProduct.product);
    await expect(buying.getByText(original.product.description, { exact: true })).toBeVisible();

    const description = "분리 서비스에서 사진 순서와 함께 수정한 카메라 설명입니다.";
    await selling.getByRole("link", { name: "마이페이지" }).click();
    await section(selling, "내 판매");
    await selling.getByRole("combobox", { name: "경매 상태" }).selectOption("SCHEDULED");
    await selling.getByRole("link", { name: title + " 수정·취소" }).click();
    await selling.getByRole("link", { name: "상품 설명·사진 편집" }).click();
    await selling.getByLabel("공개 상품 설명").fill(description);
    await selling.getByLabel(/상품 사진 \(/).setInputFiles(auctionPhoto);
    await selling.getByRole("button", { name: "사진 2 앞으로" }).click();
    await selling.getByRole("button", { name: "상품 정보 저장" }).click();
    await expect(selling).toHaveURL(/\/me\/sales\?state=SCHEDULED$/);

    const after = await request.get(publicAuction);
    const updatedImages = await request.get(publicAuction + "/images");
    const baseAfter = await request.get(catalogProduct);
    await expect(after).toBeOK();
    await expect(updatedImages).toBeOK();
    await expect(baseAfter).toBeOK();
    expect(await after.json()).toMatchObject({
      status: "SCHEDULED", auctionVersion: original.auctionVersion + 1, product: { description },
    });
    expect(await baseAfter.json()).toEqual(originalProduct);
    const { imageIds } = await updatedImages.json();
    expect(imageIds).toHaveLength(2);
    expect(imageIds[0]).not.toBe(originalId);
    expect(imageIds[1]).toBe(originalId);

    await buying.reload();
    await expect(buying.getByText(description, { exact: true })).toBeVisible();
    const firstPhoto = buying.getByRole("img", { name: title + " 사진 1", exact: true });
    await expect(firstPhoto).toHaveAttribute("src", new RegExp("/images/" + imageIds[0] + "$"));
    await expect.poll(() => firstPhoto.evaluate(image => (image as HTMLImageElement).naturalWidth)).toBeGreaterThan(0);
    if (process.env.BIDFLOW_SPLIT_REVISION_CONFLICT === "1") {
      const beforeConflict = await auctionRevision();
      expect(beforeConflict.revision).toBeTruthy();
      expect(await catalogRevisionCounts()).toEqual({ revisions: 1, images: 2, objects: 2 });
      const searchDocument = "http://127.0.0.1:19200/bidflow-search-read/_doc/" + beforeConflict.productId;
      const indexedVersion = async () => {
        const response = await request.get(searchDocument);
        return response.ok() ? (await response.json())._source?.searchVersion : null;
      };
      await expect.poll(indexedVersion).toBe(beforeConflict.searchVersion);

      const productEdit = runtime + "/api/v1/me/sales/" + id + "/product";
      const update = (version: number) => request.patch(productEdit, {
        headers: { Authorization: "Bearer " + seller.token },
        data: { version, description: "충돌 후 재시도에서 채택한 상품 설명입니다.",
          images: [{ imageId: imageIds[1] }, { imageId: imageIds[0] }] },
        timeout: 25_000,
      });
      const conflict = await withAuctionVersionConflict(async advanceVersion => {
        const [response] = await Promise.all([
          update(beforeConflict.version),
          (async () => {
            // Observe the committed Catalog revision before simulating an Auction-side competing write.
            await expect.poll(catalogRevisionCounts).toEqual({ revisions: 2, images: 4, objects: 2 });
            await advanceVersion();
          })(),
        ]);
        return response;
      });
      expect(conflict.status()).toBe(409);
      expect(await conflict.json()).toEqual({ code: "AUCTION_VERSION_MISMATCH" });
      const rejected = await auctionRevision();
      expect(rejected).toEqual({ ...beforeConflict, version: beforeConflict.version + 1 });
      expect(await indexedVersion()).toBe(beforeConflict.searchVersion);
      expect(await (await request.get(publicAuction)).json()).toMatchObject({
        auctionVersion: rejected.version, product: { description },
      });
      expect(await (await request.get(publicAuction + "/images")).json()).toEqual({ imageIds });
      expect(await catalogRevisionCounts()).toEqual({ revisions: 2, images: 4, objects: 2 });

      const retry = await update(rejected.version);
      expect(retry.status()).toBe(204);
      const accepted = await auctionRevision();
      expect(accepted.revision).not.toBe(rejected.revision);
      expect(accepted).toMatchObject({
        version: rejected.version + 1, searchVersion: rejected.searchVersion + 1, searchEvents: rejected.searchEvents + 1,
      });
      await expect.poll(indexedVersion).toBe(accepted.searchVersion);
      expect(await catalogRevisionCounts()).toEqual({ revisions: 3, images: 6, objects: 2 });
      expect(await (await request.get(publicAuction)).json()).toMatchObject({
        auctionVersion: accepted.version, product: { description: "충돌 후 재시도에서 채택한 상품 설명입니다." },
      });
      expect(await (await request.get(publicAuction + "/images")).json()).toEqual({ imageIds: [...imageIds].reverse() });
    }
  } finally {
    await Promise.all([sellerContext.close(), buyerContext.close()]);
  }
});

test("seller recovers the same split registration after Auction restarts", async ({ browser, request }) => {
  const fixtureDir = process.env.BIDFLOW_SPLIT_RECOVERY_DIR;
  test.skip(!fixtureDir, "Requires the split registration recovery runner.");
  test.setTimeout(120_000);
  const accounts = await request.get(oidc + "/accounts");
  await expect(accounts).toBeOK();
  const [seller]: TestAccount[] = await accounts.json();
  const context = await browser.newContext({ ignoreHTTPSErrors: true });
  try {
    const page = await context.newPage();
    await login(page, seller);
    await registerProfile(page, "출품 복구 검증");

    const lookupUrl = api + "/api/v1/me/listing-registration";
    let posts = 0;
    const lookupKeys = new Set<string | undefined>();
    page.on("request", call => {
      if (call.url() === api + "/api/v1/listings" && call.method() === "POST") posts++;
      if (call.url() === lookupUrl && call.method() === "GET") lookupKeys.add(call.headers()["idempotency-key"]);
    });
    const now = Date.now();
    const title = "분리 출품 복구 " + randomUUID().slice(0, 8);
    const receipt = await submitListing(page, title, {
      start: new Date(now + 30 * 60_000).toISOString().slice(0, 16),
      end: new Date(now + 60 * 60_000).toISOString().slice(0, 16),
    });
    expect(receipt.status()).toBe(202);
    const pending = await receipt.json();
    expect(pending).toMatchObject({ state: "PENDING" });
    expect(pending).not.toHaveProperty("auctionId");
    const key = await receipt.request().headerValue("idempotency-key");
    expect(key).toBeTruthy();

    const waiting = page.getByText("경매 생성 대기 중", { exact: false });
    const detail = page.getByRole("link", { name: "경매 상세 보기" });
    await expect(waiting).toBeVisible();

    await page.reload();
    // Cognito tokens are in memory. Sign in again in the same tab to restore the stored receipt.
    await page.goto(web + "/login");
    await submitNativeLogin(page);
    await expect(page).toHaveURL(web + "/");
    const [restored] = await Promise.all([
      page.waitForResponse(response => response.url() === lookupUrl && response.ok(), { timeout: 20_000 }),
      page.getByRole("main").getByRole("link", { name: "상품 등록하기" }).click(),
    ]);
    expect(await restored.json()).toEqual(pending);
    await expect(waiting).toBeVisible();

    const [outage] = await Promise.all([
      page.waitForResponse(response => response.url() === lookupUrl && response.status() === 502, { timeout: 30_000 }),
      writeFile(join(fixtureDir!, "stop-auction"), ""),
    ]);
    expect(outage.status()).toBe(502);
    await expect(detail).toHaveCount(0);

    const [confirmed] = await Promise.all([
      page.waitForResponse(async response =>
        response.url() === lookupUrl && response.ok() && (await response.json()).state === "CREATED",
      { timeout: 60_000 }),
      writeFile(join(fixtureDir!, "restart-auction"), ""),
    ]);
    const created = await confirmed.json();
    expect(created).toMatchObject({ registrationId: pending.registrationId, productId: pending.productId });
    await expect(detail).toHaveAttribute("href", "/auctions/" + created.auctionId);
    expect(posts).toBe(1);
    expect(Boolean(key && lookupKeys.size === 1 && lookupKeys.has(key)), "모든 조회는 첫 접수의 키를 사용한다.").toBe(true);

    const search = "http://127.0.0.1:18087/api/v1/listings/search?" + new URLSearchParams({ q: title });
    await expect.poll(async () => {
      const response = await request.get(search);
      return response.ok() ? (await response.json()).items.map((item: { auctionId: string }) => item.auctionId) : null;
    }, { timeout: 20_000 }).toEqual([created.auctionId]);
  } finally {
    await context.close();
  }
});

test.describe("Cognito bid regression", () => {
  test.skip(process.env.BIDFLOW_BID_REGRESSION !== "1", "Requires the isolated bid regression runner.");
  test.setTimeout(100_000);

  function auth(account: TestAccount) {
    return { Authorization: "Bearer " + account.token };
  }

  async function readAuction(request: APIRequestContext, auctionId: string) {
    const response = await request.get(runtime + "/api/v1/auctions/" + auctionId);
    await expect(response).toBeOK();
    return response.json();
  }

  async function openAuction(page: Page, auctionId: string, title: string) {
    const [socket] = await Promise.all([
      page.waitForEvent("websocket", { predicate: value => value.url() === "wss://localhost:18443/ws" }),
      page.evaluate(id => {
        window.history.pushState({}, "", "/auctions/" + id);
        window.dispatchEvent(new PopStateEvent("popstate"));
      }, auctionId),
    ]);
    await expect(page.getByRole("heading", { name: title, exact: true })).toBeVisible();
    return socket;
  }

  async function bidFromPage(page: Page, amount: string, kind: "DIRECT" | "AUTO_MAX") {
    await page.getByLabel("입찰 방식").selectOption(kind);
    await page.getByLabel("입찰 금액", { exact: true }).fill(amount);
    await page.getByRole("button", { name: "입찰 내용 확인" }).click();
    const [receipt] = await Promise.all([
      page.waitForResponse(response => response.request().method() === "POST" && response.url().endsWith("/bid-requests")),
      page.getByRole("button", { name: "입찰 요청", exact: true }).click(),
    ]);
    expect(receipt.status()).toBe(202);
    const { bidRequestId } = await receipt.json();
    const key = await receipt.request().headerValue("idempotency-key");
    expect(bidRequestId).toBeTruthy();
    expect(key).toBeTruthy();
    return { bidRequestId, key: key! };
  }

  async function postBid(request: APIRequestContext, auctionId: string, actor: TestAccount, amount: number, key: string = randomUUID()) {
    return request.post(runtime + "/api/v1/auctions/" + auctionId + "/bid-requests", {
      headers: { ...auth(actor), "Idempotency-Key": key }, data: { bidKind: "DIRECT", amount },
    });
  }

  function parseBidFrame(payload: string) {
    const body = /^MESSAGE\r?\n[\s\S]*?\r?\n\r?\n([^\0]+)\0?$/.exec(payload)?.[1];
    return body ? parseBidResultMessage(body) : null;
  }

  test("authenticated seller registers an auction that closes unsold without bids", async ({ browser, request }) => {
    const accounts = await request.get(oidc + "/accounts");
    await expect(accounts).toBeOK();
    const [seller]: TestAccount[] = await accounts.json();
    const context = await browser.newContext({ ignoreHTTPSErrors: true });
    try {
      const page = await context.newPage();
      await setClock(request, seller, "2030-01-01T12:00:00Z");
      await login(page, seller);
      await registerProfile(page, "유찰 회귀 판매자");
      const title = "무입찰 유찰 카메라 " + randomUUID().slice(0, 8);
      const id = await registerAuction(page, title);
      await openAuction(page, id, title);
      await setClock(request, seller, "2030-01-01T12:30:00Z");
      await expect(page.getByText("유찰", { exact: true })).toBeVisible({ timeout: 15_000 });
      await expect(page.getByRole("form", { name: "입찰 요청" })).toHaveCount(0);
      expect(await readAuction(request, id)).toMatchObject({ status: "ENDED", outcome: "UNSOLD", finalPrice: null });
    } finally {
      await context.close();
    }
  });

  test("competing automatic bids extend closing and a late bid is rejected privately", async ({ browser, request }) => {
    const accounts = await request.get(oidc + "/accounts");
    await expect(accounts).toBeOK();
    const [seller, buyerA, buyerB]: TestAccount[] = await accounts.json();
    const contexts = await Promise.all([seller, buyerA, buyerB].map(() => browser.newContext({ ignoreHTTPSErrors: true })));
    try {
      const [selling, firstBuyer, secondBuyer] = await Promise.all(contexts.map(context => context.newPage()));
      await setClock(request, seller, "2030-01-01T12:00:00Z");
      await Promise.all([login(selling, seller), login(firstBuyer, buyerA), login(secondBuyer, buyerB)]);
      await Promise.all([registerProfile(selling, "자동 입찰 판매자"), registerProfile(firstBuyer, "첫 입찰자"),
        registerProfile(secondBuyer, "둘째 입찰자")]);
      const title = "자동 입찰 카메라 " + randomUUID().slice(0, 8);
      const id = await registerAuction(selling, title);
      await setClock(request, seller, "2030-01-01T12:29:00Z");
      const [firstSocket, secondSocket] = await Promise.all([
        openAuction(firstBuyer, id, title), openAuction(secondBuyer, id, title),
      ]);
      const otherResults = new Set<string>();
      firstSocket.on("framereceived", ({ payload }) => {
        const result = parseBidFrame(payload.toString());
        if (result) otherResults.add(result.bidRequestId);
      });
      await bidFromPage(firstBuyer, "30000", "AUTO_MAX");
      await expect(firstBuyer.getByText("입찰이 승인되었습니다. 이 요청 처리 당시 최고 입찰자였습니다.")).toBeVisible({ timeout: 15_000 });
      await expect(firstBuyer.locator('time[datetime="2030-01-01T12:35:00Z"]')).toBeVisible();
      const second = await bidFromPage(secondBuyer, "20000", "AUTO_MAX");
      await expect(secondBuyer.getByText("입찰이 승인되었습니다. 이 요청 처리 당시 최고 입찰자가 아니었습니다.")).toBeVisible();
      await expect(firstBuyer.getByText("21,000원", { exact: true })).toBeVisible();
      await expect(secondBuyer.getByText("21,000원", { exact: true })).toBeVisible();
      await expect(secondBuyer.getByText("30,000원", { exact: true })).toHaveCount(0);

      await setClock(request, seller, "2030-01-01T12:30:00Z");
      expect(await readAuction(request, id)).toMatchObject({
        status: "ACTIVE", endsAt: "2030-01-01T12:35:00Z", currentPrice: 21_000, outcome: null,
      });
      await setClock(request, seller, "2030-01-01T12:35:00Z");
      for (const buyer of [firstBuyer, secondBuyer]) {
        await expect(buyer.getByText("낙찰 · 21,000원", { exact: true })).toBeVisible({ timeout: 15_000 });
        await expect(buyer.getByRole("form", { name: "입찰 요청" })).toHaveCount(0);
      }
      await expect(firstBuyer.getByText("내가 낙찰받았습니다.", { exact: true })).toBeVisible();
      await expect(secondBuyer.getByText("패찰했습니다.", { exact: true })).toBeVisible();
      const closed = await readAuction(request, id);
      expect(closed).toMatchObject({ status: "ENDED", outcome: "SOLD", finalPrice: 21_000 });

      const [frame, late] = await Promise.all([
        secondSocket.waitForEvent("framereceived", {
          timeout: 15_000,
          predicate: ({ payload }) => {
            const result = parseBidFrame(payload.toString());
            return result?.auctionId === id && result.reason === "AUCTION_ENDED";
          },
        }),
        postBid(request, id, buyerB, 35_000),
      ]);
      expect(late.status()).toBe(202);
      const { bidRequestId } = await late.json();
      expect(parseBidFrame(frame.payload.toString())).toMatchObject({
        bidRequestId, decision: "REJECTED", reason: "AUCTION_ENDED", currentPrice: 21_000,
      });
      for (const privateId of [second.bidRequestId, bidRequestId]) {
        expect(otherResults.has(privateId)).toBe(false);
        expect((await request.get(runtime + "/api/v1/bid-requests/" + privateId, { headers: auth(buyerA) })).status()).toBe(404);
      }
      expect(await readAuction(request, id)).toEqual(closed);
    } finally {
      await Promise.all(contexts.map(context => context.close()));
    }
  });

  test("direct bid replay keeps the receipt while a new key creates a new bid", async ({ browser, request }) => {
    const accounts = await request.get(oidc + "/accounts");
    await expect(accounts).toBeOK();
    const [seller, buyer, rival]: TestAccount[] = await accounts.json();
    const contexts = await Promise.all([seller, buyer, rival].map(() => browser.newContext({ ignoreHTTPSErrors: true })));
    try {
      const [selling, bidding, competing] = await Promise.all(contexts.map(context => context.newPage()));
      await setClock(request, seller, "2030-01-01T12:00:00Z");
      await Promise.all([login(selling, seller), login(bidding, buyer), login(competing, rival)]);
      await Promise.all([registerProfile(selling, "멱등 검증 판매자"), registerProfile(bidding, "멱등 검증 입찰자"),
        registerProfile(competing, "멱등 검증 경쟁자")]);
      const title = "입찰 재시도 카메라 " + randomUUID().slice(0, 8);
      const id = await registerAuction(selling, title);
      await setClock(request, seller, "2030-01-01T12:20:00Z");
      await openAuction(bidding, id, title);

      const first = await bidFromPage(bidding, "12000", "DIRECT");
      const price = bidding.getByText("현재가", { exact: true }).locator("..");
      await expect(price.getByText("12,000원", { exact: true })).toBeVisible({ timeout: 15_000 });
      const replay = await postBid(request, id, buyer, 12_000, first.key);
      expect(replay.status()).toBe(202);
      expect(await replay.json()).toMatchObject({ bidRequestId: first.bidRequestId });
      const mismatch = await postBid(request, id, buyer, 13_000, first.key);
      expect(mismatch.status()).toBe(409);
      expect(await mismatch.json()).toEqual({ code: "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH" });
      expect(await readAuction(request, id)).toMatchObject({ currentPrice: 12_000, acceptedBidCount: 1 });

      expect((await postBid(request, id, rival, 13_000)).status()).toBe(202);
      await expect(price.getByText("13,000원", { exact: true })).toBeVisible({ timeout: 15_000 });
      const next = await bidFromPage(bidding, "14000", "DIRECT");
      expect(next.bidRequestId).not.toBe(first.bidRequestId);
      expect(next.key).not.toBe(first.key);
      await expect(price.getByText("14,000원", { exact: true })).toBeVisible({ timeout: 15_000 });
      await expect.poll(() => readAuction(request, id)).toMatchObject({ currentPrice: 14_000, acceptedBidCount: 3 });
    } finally {
      await Promise.all(contexts.map(context => context.close()));
    }
  });
});
