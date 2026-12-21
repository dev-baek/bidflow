import { expect, test, type Page } from "@playwright/test";
import { nativeTokens, mockNativeCognito, submitNativeLogin } from "../e2e-fixtures/native-cognito";

const app = "http://localhost:4175";
const api = "https://api.bidflow.test";
const tokens = nativeTokens("browserTest");
const accessToken = tokens.AccessToken;
const listing = {
  productId: "product-example", auctionId: "example", title: "브라우저 테스트 경매",
  categoryId: "DIGITAL", currentPrice: 10_000, endsAt: "2099-01-01T00:00:00Z", status: "ACTIVE",
};
const cors = {
  "access-control-allow-origin": app,
  "access-control-allow-methods": "GET, POST, PATCH, OPTIONS",
  "access-control-allow-headers": "authorization, content-type, idempotency-key",
};

async function fixture(page: Page) {
  const external: string[] = [];
  const rest: Array<{ path: string; headers: Record<string, string> }> = [];
  const frames: string[] = [];
  let closed = 0;
  await page.routeWebSocket("**/*", (socket) => {
    if (socket.url() !== "wss://api.bidflow.test/ws") return socket.close();
    socket.onMessage((frame) => {
      frames.push(String(frame));
      if (String(frame).startsWith("CONNECT\n")) socket.send("CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0");
      if (String(frame).startsWith("DISCONNECT\n")) {
        const receipt = String(frame).match(/^receipt:(.+)$/m)?.[1];
        if (receipt) socket.send(`RECEIPT\nreceipt-id:${receipt}\n\n\0`);
      }
    });
    socket.onClose(() => { closed++; });
  });
  await page.route("**/*", async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    if (url.origin === app) return route.continue();
    if (url.origin === api && request.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    if (url.origin === api) {
      const { pathname } = url;
      rest.push({ path: pathname, headers: await request.allHeaders() });
      if (pathname === "/api/v1/listings/search" && request.method() === "GET") {
        return route.fulfill({ headers: cors, json: { items: [listing], nextCursor: null } });
      }
      if (pathname === "/api/v1/auctions/example/bid-requests" && request.method() === "POST") {
        return route.fulfill({ status: 401, headers: cors, json: {} });
      }
      if (pathname !== "/api/v1/auctions/example" || request.method() !== "GET") return route.abort();
      return route.fulfill({ headers: cors, json: {
        ...listing, hasThumbnail: false, auctionVersion: 1, outcome: null, finalPrice: null,
      } });
    }
    external.push(url.origin);
    return route.abort();
  });
  return { external, rest, frames, closed: () => closed };
}

test("Chromium signs in via SRP and sends the access token only on protected REST and STOMP", async ({ page }) => {
  const auth = await fixture(page);
  const native = await mockNativeCognito(page, "browserTest", tokens);
  await page.goto("/login");
  await expect(page.getByLabel("테스트 사용자 ID")).toHaveCount(0);
  await submitNativeLogin(page);
  await expect(page.getByRole("main").getByText("로그인했습니다.", { exact: true })).toBeVisible();
  await expect(page).toHaveURL(app + "/");
  expect(native).toEqual(["AWSCognitoIdentityProviderService.InitiateAuth"]);
  expect(auth.external).toHaveLength(0);
  expect(await page.evaluate(() => [Object.values(sessionStorage), Object.values(localStorage)])).toEqual([[], []]);

  const homeSearch = page.getByRole("search", { name: "홈 상품 검색" });
  await homeSearch.getByRole("searchbox").fill("브라우저");
  await homeSearch.getByRole("searchbox").press("Enter");
  const auctionNav = page.getByRole("navigation", { name: "주 메뉴" }).getByRole("link", { name: "경매" });
  await expect(auctionNav).toHaveAttribute("aria-current", "page");
  await page.getByRole("link", { name: listing.title }).click();
  await expect(auctionNav).toHaveAttribute("aria-current", "location");
  await expect(page.getByRole("heading", { name: listing.title })).toBeVisible();
  await expect.poll(() => auth.frames.some(frame => frame.includes("destination:/user/queue/bid-results"))).toBe(true);
  expect(auth.frames.find(frame => frame.startsWith("CONNECT\n"))).toContain(`Authorization:Bearer ${accessToken}\n`);
  for (const path of ["/api/v1/listings/search", "/api/v1/auctions/example"]) {
    const request = auth.rest.find(entry => entry.path === path);
    expect(request).toBeDefined();
    expect(request?.headers.authorization).toBeUndefined();
    expect(request?.headers["x-actor-id"]).toBeUndefined();
  }
  await page.getByLabel("입찰 금액").fill("15000");
  await page.getByRole("button", { name: "입찰 내용 확인" }).click();
  await page.getByRole("button", { name: "입찰 요청" }).click();
  await expect(page.getByRole("main").getByRole("link", { name: "로그인하고 입찰하기" })).toBeVisible();
  const bid = auth.rest.find(request => request.path.endsWith("/bid-requests"));
  expect(bid?.headers.authorization).toBe(`Bearer ${accessToken}`);
  expect(bid?.headers["x-actor-id"]).toBeUndefined();
  expect(bid?.headers["idempotency-key"]).toBeTruthy();
  await expect.poll(auth.closed).toBe(1);
  await page.getByRole("main").getByRole("link", { name: "로그인하고 입찰하기" }).click();
  await expect(page.getByRole("button", { name: "로그인", exact: true })).toBeVisible();
});

test("Chromium clears unsupported SDK challenges without retaining secrets or authenticating", async ({ page }) => {
  await fixture(page);
  await mockNativeCognito(page, "browserTest", tokens, true);
  await page.goto("/login");
  await submitNativeLogin(page);
  await expect(page.getByRole("alert")).toContainText("지원하지 않는 인증");
  await expect(page.getByRole("button", { name: "로그인", exact: true })).toBeEnabled();
  expect(await page.evaluate(() => [Object.values(sessionStorage), Object.values(localStorage)])).toEqual([[], []]);
  await expect(page).toHaveURL(app + "/login");
  await page.evaluate(() => sessionStorage.setItem("CognitoSignInState.signInSession", "interrupted-fixture-secret"));
  await page.reload();
  await expect(page.getByRole("button", { name: "로그인", exact: true })).toBeVisible();
  expect(await page.evaluate(() => sessionStorage.getItem("CognitoSignInState.signInSession"))).toBeNull();
});

test("Chromium registers, resends and verifies entirely on BidFlow and never auto-signs in", async ({ page }) => {
  const auth = await fixture(page);
  const requests = await mockNativeCognito(page, "browserTest", tokens);
  await page.clock.install();
  await page.goto("/login");
  await page.getByRole("button", { name: "이메일 회원가입" }).click();
  await expect(page).toHaveURL(app + "/signup");
  await expect(page.getByRole("heading", { name: "회원가입" })).toBeVisible();
  await page.getByLabel("이메일", { exact: true }).fill("member@example.test");
  await page.getByLabel("비밀번호", { exact: true }).fill("FixturePassword123!");
  await page.getByLabel("비밀번호 확인").fill("FixturePassword123!");
  await page.getByRole("button", { name: "회원가입", exact: true }).click();
  await expect(page).toHaveURL(app + "/auth/verify-email");
  await expect(page.getByRole("heading", { name: "이메일 인증" })).toBeVisible();
  await expect(page.getByLabel("이메일", { exact: true })).toHaveValue("member@example.test");
  await expect(page.getByRole("button", { name: /인증번호 재전송/ })).toBeDisabled();
  await page.clock.fastForward(31_000);
  await page.getByRole("button", { name: /인증번호 재전송/ }).click();
  await expect(page.getByRole("button", { name: /인증번호 재전송/ })).toBeDisabled();
  await page.getByLabel("인증번호").fill("000000");
  await page.getByRole("button", { name: "인증 완료" }).click();
  await expect(page.getByRole("alert")).toContainText("인증번호");
  await expect(page.getByText("private fixture detail")).toHaveCount(0);
  await page.getByLabel("인증번호").fill("123456");
  await page.getByRole("button", { name: "인증 완료" }).click();
  await expect(page).toHaveURL(app + "/login");
  await expect(page.getByText("이메일 인증이 완료되었습니다. 로그인하세요.")).toBeVisible();
  expect(requests.map(s => s.split(".").at(-1))).toEqual(["SignUp", "ResendConfirmationCode", "ConfirmSignUp", "ConfirmSignUp"]);
  expect(auth.external).toEqual([]);
  expect(await page.evaluate(() => [Object.values(sessionStorage), Object.values(localStorage)])).toEqual([[], []]);
});

test("Chromium completes password recovery without navigation off-site or automatic authentication", async ({ page }) => {
  const auth = await fixture(page);
  const requests = await mockNativeCognito(page, "browserTest", tokens);
  await page.goto("/login");
  await page.getByRole("button", { name: "비밀번호 재설정" }).click();
  await expect(page).toHaveURL(app + "/auth/reset-password");
  await expect(page.getByRole("heading", { name: "비밀번호 재설정" })).toBeVisible();
  await page.getByLabel("이메일", { exact: true }).fill("member@example.test");
  await page.getByRole("button", { name: "인증번호 요청" }).click();
  await page.getByLabel("인증번호").fill("123456");
  await page.getByLabel("새 비밀번호").fill("NewFixturePassword123!");
  await page.getByLabel("비밀번호 확인").fill("NewFixturePassword123!");
  await page.getByRole("button", { name: "비밀번호 재설정", exact: true }).click();
  await expect(page).toHaveURL(app + "/login");
  await expect(page.getByText("비밀번호 재설정이 완료되었습니다. 로그인하세요.")).toBeVisible();
  expect(requests.map(s => s.split(".").at(-1))).toEqual(["ForgotPassword", "ConfirmForgotPassword"]);
  expect(auth.external).toEqual([]);
  expect(await page.evaluate(() => [Object.values(sessionStorage), Object.values(localStorage)])).toEqual([[], []]);
});

test("Chromium discards obsolete callback and reload starts confirmation without retained email", async ({ page }) => {
  const auth = await fixture(page);
  await page.addInitScript(() => sessionStorage.setItem("bidflow.cognito.pending", "old-proof"));
  await page.goto("/auth/callback?code=old&state=old");
  await expect(page).toHaveURL(app + "/login");
  expect(auth.external).toEqual([]);
  expect(await page.evaluate(() => sessionStorage.getItem("bidflow.cognito.pending"))).toBeNull();
  await page.goto("/auth/verify-email");
  await page.getByLabel("이메일", { exact: true }).fill("member@example.test");
  await page.getByLabel("인증번호").fill("123456");
  await page.reload();
  await expect(page.getByLabel("이메일", { exact: true })).toHaveValue("");
  await expect(page.getByLabel("인증번호")).toHaveValue("");
});

for (const width of [320, 390, 768, 1280]) {
  test(`Chromium account forms have no horizontal overflow at ${width}px`, async ({ page }) => {
    await fixture(page);
    await page.setViewportSize({ width, height: 900 });
    for (const path of ["/signup", "/auth/verify-email", "/auth/reset-password"]) {
      await page.goto(path);
      await expect(page.getByLabel("이메일", { exact: true })).toBeVisible();
      expect(await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)).toBe(0);
    }
  });
}

test("Chromium opens auction activity and registers a profile from account settings", async ({ page }) => {
  await fixture(page);
  await mockNativeCognito(page, "browserTest", tokens);
  await page.goto("/me/settings");
  await expect(page).toHaveURL(app + "/login");

  let profile: { nickname: string; version: number } | undefined;
  await page.route(api + "/api/v1/me/profile", async (route) => {
    const request = route.request();
    if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    expect(await request.headerValue("authorization")).toBe("Bearer " + accessToken);
    if (request.method() === "POST") {
      expect(request.postDataJSON()).toEqual({ nickname: "경매회원" });
      profile = { nickname: "경매회원", version: 0 };
      return route.fulfill({ status: 201, headers: cors, json: profile });
    }
    expect(request.method()).toBe("GET");
    return route.fulfill({ status: profile ? 200 : 404, headers: cors, json: profile ?? {} });
  });

  await submitNativeLogin(page);
  await page.getByRole("link", { name: "마이페이지" }).click();
  const menu = page.getByRole("navigation", { name: "마이페이지 메뉴" });
  await expect(menu.getByRole("link", { name: "경매 활동" })).toHaveAttribute("aria-current", "page");
  await expect(page.getByRole("link", { name: "경매 둘러보기" })).toBeVisible();
  await expect(page.getByLabel("닉네임")).toHaveCount(0);

  await menu.getByRole("link", { name: "계정 설정" }).click();
  await expect(page).toHaveURL(app + "/me/settings");
  const nickname = page.getByRole("textbox", { name: "닉네임" });
  const submit = page.getByRole("button", { name: "프로필 등록" });
  for (const width of [320, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    const field = await nickname.boundingBox();
    const button = await submit.boundingBox();
    expect(field).not.toBeNull();
    expect(button).not.toBeNull();
    expect(button!.y - field!.y - field!.height).toBeGreaterThanOrEqual(12);
    expect(field!.x + field!.width).toBeLessThanOrEqual(width);
    if (width === 1440) expect(field!.width).toBeLessThan(500);
  }
  await page.route(api + "/api/v1/auctions/example/bid-requests", async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    return route.fulfill({ status: 403, headers: cors, json: { code: "PROFILE_REQUIRED" } });
  });
  await menu.getByRole("link", { name: "경매 활동" }).click();
  await page.getByRole("link", { name: "경매 둘러보기" }).click();
  await page.getByRole("link", { name: listing.title }).click();
  await page.getByLabel("입찰 금액").fill("15000");
  await page.getByRole("button", { name: "입찰 내용 확인" }).click();
  await page.getByRole("button", { name: "입찰 요청" }).click();
  await page.getByRole("link", { name: "마이페이지에서 프로필을 등록" }).click();
  await expect(page).toHaveURL(app + "/me/settings?returnTo=%2Fauctions%2Fexample");

  await nickname.fill("경매회원");
  await submit.click();
  await expect(page).toHaveURL(app + "/auctions/example");
  await page.getByRole("link", { name: "마이페이지" }).click();
  await menu.getByRole("link", { name: "계정 설정" }).click();
  await expect(nickname).toHaveValue("경매회원");
  await expect(page.getByRole("button", { name: "변경 저장" })).toBeVisible();
  await expect(page.getByRole("button", { name: "탈퇴 조건 확인" })).toBeVisible();
});

test("Chromium shows private bid history, refreshes the lead and filters final results", async ({ page }) => {
  await fixture(page);
  await mockNativeCognito(page, "browserTest", tokens);
  await page.goto("/me/bids");
  await expect(page).toHaveURL(app + "/login");

  let lead = "LEADING";
  let failPage = true;
  const active = {
    auctionId: "example", title: "클래식 필름 카메라", state: lead, hasThumbnail: true, lastBidKind: "AUTO_MAX",
    lastSubmittedAmount: 25_000, currentPrice: 18_000, finalPrice: null, endsAt: "2026-12-23T12:00:00Z",
  };
  const won = {
    ...active, auctionId: "won", title: "35mm 클래식 필름 카메라", state: "WON",
    lastBidKind: "DIRECT", lastSubmittedAmount: 12_000, currentPrice: 12_000, finalPrice: 12_000, endsAt: "2026-12-20T12:00:00Z",
  };
  await page.route(api + "/api/v1/me/bids**", async (route) => {
    const request = route.request();
    if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    expect(await request.headerValue("authorization")).toBe("Bearer " + accessToken);
    const params = new URL(request.url()).searchParams;
    if (params.get("cursor") === "next" && failPage) {
      failPage = false;
      return route.fulfill({ status: 503, headers: cors, json: {} });
    }
    const state = params.get("state");
    if (state || params.get("cursor")) return route.fulfill({
      headers: cors, json: { items: !state || state === "WON" ? [won] : [], nextCursor: null },
    });
    return route.fulfill({ headers: cors, json: { items: [{ ...active, state: lead, currentPrice: lead === "OUTBID" ? 26_000 : active.currentPrice }], nextCursor: "next" } });
  });

  await page.route(/\/api\/v1\/auctions\/(example|won)\/images\/thumbnail$/, route => route.fulfill({
    path: "e2e-fixtures/auction-camera.jpg", contentType: "image/jpeg",
  }));
  await submitNativeLogin(page);
  await page.getByRole("link", { name: "마이페이지" }).click();
  const menu = page.getByRole("navigation", { name: "마이페이지 메뉴" });
  await menu.getByRole("link", { name: "내 입찰", exact: true }).click();
  await expect(page).toHaveURL(app + "/me/bids");
  const list = page.getByRole("list", { name: "입찰한 경매" });
  await expect(list.getByText("현재 선두")).toBeVisible();
  await expect(list.getByText("마지막 제출 최대가")).toBeVisible();
  await expect(list.getByText("25,000원")).toBeVisible();
  await expect(list.getByText("18,000원")).toBeVisible();

  lead = "OUTBID";
  await page.getByRole("button", { name: "현재 상태 확인" }).click();
  await expect(list.getByText("추월됨")).toBeVisible();
  await expect(list.getByText("26,000원")).toBeVisible();
  await page.getByRole("button", { name: "더 보기" }).click();
  await expect(page.getByText("입찰한 경매 목록을 불러오지 못했습니다.")).toBeVisible();
  await expect(list.getByRole("listitem")).toHaveCount(1);
  await page.getByRole("button", { name: "다시 시도" }).click();
  await expect(list.getByRole("listitem")).toHaveCount(2);
  await expect(list.getByText("확정 낙찰가")).toBeVisible();

  const filter = page.getByRole("combobox", { name: "경매 상태" });
  await filter.selectOption("LOST");
  await expect(page.getByText("이 상태에 해당하는 경매가 없습니다.")).toBeVisible();
  await menu.getByRole("link", { name: "낙찰 내역", exact: true }).click();
  await expect(page).toHaveURL(app + "/me/bids?state=WON");
  await expect(page.getByRole("heading", { name: "낙찰 내역" })).toBeVisible();
  await expect(menu.getByRole("link", { name: "낙찰 내역" })).toHaveAttribute("aria-current", "page");
  await expect(list.getByRole("listitem")).toHaveCount(1);
  await expect(list.getByRole("link", { name: won.title, exact: true })).toHaveAttribute("href", "/auctions/won");
  await expect(list.getByRole("link", { name: won.title + " 상세 보기" })).toHaveAttribute("href", "/auctions/won");
  await expect.poll(() => list.locator("img").evaluate((image: HTMLImageElement) => image.naturalWidth)).toBeGreaterThan(0);
});

test("Chromium shows marketplace activity with live-data links and responsive navigation", async ({ page }) => {
  await fixture(page);
  await mockNativeCognito(page, "browserTest", tokens);
  await page.route(api + "/api/v1/me/profile", route => route.fulfill({
    headers: cors, json: { nickname: "카메라수집가", version: 1 },
  }));
  await page.route(api + "/api/v1/me/bids", route => route.fulfill({
    headers: cors, json: { items: [
      { auctionId: "film-camera", title: "35mm 필름 카메라", state: "LEADING", currentPrice: 41_000, finalPrice: null },
      { auctionId: "lens", title: "수동 단렌즈 50mm", state: "WON", currentPrice: 32_000, finalPrice: 32_000 },
    ], nextCursor: null },
  }));
  await page.route(url => url.origin === api && url.pathname === "/api/v1/listings/search"
    && url.searchParams.get("sort") === "ENDING_SOON", async route => {
    expect(await route.request().headerValue("authorization")).toBeNull();
    return route.fulfill({ headers: cors, json: { items: [
      { ...listing, title: "클래식 필름 카메라", hasThumbnail: true, currentPrice: 56_000 },
    ], nextCursor: null } });
  });
  await page.route(api + "/api/v1/auctions/example/images/thumbnail", route => route.fulfill({
    path: "e2e-fixtures/auction-camera.jpg", contentType: "image/jpeg",
  }));

  await page.goto("/login");
  await submitNativeLogin(page);
  await page.getByRole("link", { name: "마이페이지" }).click();
  const bids = page.getByRole("region", { name: "참여한 경매" });
  const market = page.getByRole("region", { name: "마감이 가까운 경매" });
  await expect(page.getByText("카메라수집가 님")).toBeVisible();
  await expect(bids.getByRole("link", { name: "35mm 필름 카메라" })).toHaveAttribute("href", "/auctions/film-camera");
  await expect(bids.getByText("41,000원")).toBeVisible();
  await expect(bids.getByRole("link", { name: "낙찰", exact: true })).toHaveAttribute("href", "/me/bids?state=WON");
  await expect(market.getByRole("link", { name: "클래식 필름 카메라" })).toHaveAttribute("href", "/auctions/example");
  await expect(market.locator("img")).toHaveJSProperty("complete", true);
  for (const width of [1440, 390, 320]) {
    await page.setViewportSize({ width, height: 900 });
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
    await expect(page.getByRole("navigation", { name: "마이페이지 메뉴" }).getByRole("link", { name: "내 입찰" })).toBeVisible();
  }
});

test("Chromium shows the seller's auction rows, filters results and opens the listing actions", async ({ page }) => {
  await fixture(page);
  await mockNativeCognito(page, "browserTest", tokens);
  await page.goto("/me/sales");
  await expect(page).toHaveURL(app + "/login");

  const active = {
    auctionId: "example", title: "클래식 필름 카메라", state: "ACTIVE", hasThumbnail: true,
    currentPrice: 56_000, finalPrice: null, endsAt: "2026-12-23T12:00:00Z",
  };
  const sold = {
    auctionId: "sold", title: "35mm 필름 카메라 세트", state: "SOLD", hasThumbnail: true,
    currentPrice: 73_000, finalPrice: 73_000, endsAt: "2026-12-20T12:00:00Z",
  };
  let failFirst = true;
  await page.route(api + "/api/v1/me/sales**", async route => {
    const request = route.request();
    if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    expect(await request.headerValue("authorization")).toBe("Bearer " + accessToken);
    if (failFirst) {
      failFirst = false;
      return route.fulfill({ status: 503, headers: cors, json: {} });
    }
    const params = new URL(request.url()).searchParams;
    const state = params.get("state");
    const next = params.get("cursor") === "next-sale";
    const items = next || state === "SOLD" ? [sold] : state && state !== "ACTIVE" ? [] : [active];
    return route.fulfill({ headers: cors, json: { items, nextCursor: next || state ? null : "next-sale" } });
  });
  await page.route(/\/api\/v1\/auctions\/(example|sold)\/images\/thumbnail$/, route => route.fulfill({
    path: "e2e-fixtures/auction-camera.jpg", contentType: "image/jpeg",
  }));

  await submitNativeLogin(page);
  await page.getByRole("link", { name: "마이페이지" }).click();
  const menu = page.getByRole("navigation", { name: "마이페이지 메뉴" });
  await menu.getByRole("link", { name: "내 판매" }).click();
  await expect(page).toHaveURL(app + "/me/sales");
  await expect(menu.getByRole("link", { name: "내 판매" })).toHaveAttribute("aria-current", "page");
  await expect(page.getByRole("alert")).toHaveText("등록한 경매 목록을 불러오지 못했습니다.");
  await page.getByRole("button", { name: "다시 시도" }).click();

  const list = page.getByRole("list", { name: "등록한 경매" });
  await expect(list.getByText("진행 중")).toBeVisible();
  await expect(list.getByText("56,000원")).toBeVisible();
  await page.getByRole("button", { name: "더 보기" }).click();
  await expect(list.getByRole("listitem")).toHaveCount(2);
  await expect(list.getByText("낙찰 확정", { exact: true })).toBeVisible();
  await expect(list.getByText("확정 낙찰가")).toBeVisible();
  await expect(list.getByText("73,000원")).toBeVisible();
  await expect.poll(() => list.locator("img").first().evaluate((image: HTMLImageElement) => image.naturalWidth)).toBeGreaterThan(0);
  await expect(page.getByRole("link", { name: "상품 등록하기" })).toHaveAttribute("href", "/listings/new");
  await expect(list.getByRole("link", { name: sold.title + " 상세 보기" })).toHaveAttribute("href", "/auctions/sold");

  const filter = page.getByRole("combobox", { name: "경매 상태" });
  await filter.selectOption("UNSOLD");
  await expect(page.getByText("이 상태에 해당하는 경매가 없습니다.")).toBeVisible();
  await filter.selectOption("SOLD");
  await expect(page).toHaveURL(app + "/me/sales?state=SOLD");
  await expect(list.getByRole("listitem")).toHaveCount(1);
  await expect(list.getByRole("link", { name: sold.title, exact: true })).toBeVisible();
  for (const width of [1440, 390, 320]) {
    await page.setViewportSize({ width, height: 900 });
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width);
  }
});

test("Chromium saves private bookmarks from search, shows them in detail and retains them after login", async ({ page }) => {
  await fixture(page);
  await mockNativeCognito(page, "browserTest", tokens);
  const active = {
    ...listing, title: "클래식 필름 카메라", state: "ACTIVE", hasThumbnail: true, currentPrice: 56_000,
    finalPrice: null, endsAt: new Date(Date.now() + 172_800_000).toISOString(),
  };
  const ended = {
    ...active, auctionId: "saved-ended", title: "35mm 필름 카메라 세트", state: "SOLD",
    currentPrice: 41_000, finalPrice: 41_000, endsAt: new Date(Date.now() - 86_400_000).toISOString(),
  };
  await page.route(api + "/api/v1/listings/search?*", route => route.fulfill({
    headers: cors, json: { items: [active], nextCursor: null },
  }));
  await page.route(api + "/api/v1/auctions/example", route => route.fulfill({
    headers: cors, json: { ...active, auctionVersion: 1, outcome: null },
  }));
  await page.route(api + "/api/v1/auctions/example/images", route => route.fulfill({
    headers: cors, json: { imageIds: ["camera-front"] },
  }));
  await page.route(api + "/api/v1/auctions/example/images/camera-front", route => route.fulfill({
    path: "e2e-fixtures/auction-camera.jpg", contentType: "image/jpeg",
  }));
  const saved = new Set([ended.auctionId]);
  let fail = true;
  await page.route(api + "/api/v1/me/watchlist**", async route => {
    const request = route.request();
    if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    expect(await request.headerValue("authorization")).toBe("Bearer " + accessToken);
    const url = new URL(request.url());
    if (url.pathname.endsWith("/status")) {
      expect(request.method()).toBe("GET");
      return route.fulfill({ headers: cors, json: {
        savedAuctionIds: url.searchParams.getAll("auctionId").filter(id => saved.has(id)),
      } });
    }
    if (request.method() === "PATCH") {
      if (fail) {
        fail = false;
        return route.fulfill({ headers: cors, status: 503, json: {} });
      }
      const id = url.pathname.split("/").at(-1)!;
      const { saved: value } = request.postDataJSON() as { saved: boolean };
      if (value) saved.add(id);
      else saved.delete(id);
      return route.fulfill({ headers: cors, json: { saved: value } });
    }
    const state = url.searchParams.get("state");
    return route.fulfill({ headers: cors, json: {
      items: [active, ended].filter(item => saved.has(item.auctionId) && (!state || item.state === state)),
      nextCursor: null,
    } });
  });
  await page.route(/\/api\/v1\/auctions\/(example|saved-ended)\/images\/thumbnail$/, route => route.fulfill({
    path: "e2e-fixtures/auction-camera.jpg", contentType: "image/jpeg",
  }));

  await page.goto("/me/watchlist");
  await expect(page).toHaveURL(app + "/login");
  await submitNativeLogin(page);
  const search = page.getByRole("search", { name: "홈 상품 검색" });
  await search.getByRole("searchbox").fill("카메라");
  await search.getByRole("searchbox").press("Enter");
  const product = page.getByRole("link", { name: active.title, exact: true });
  const save = page.getByRole("button", { name: active.title + " 관심 경매 저장" });
  await expect(save).toHaveAttribute("aria-pressed", "false");
  await save.focus();
  await page.keyboard.press("Space");
  await expect(page.getByText("관심 경매를 변경하지 못했어요. 다시 눌러 주세요.")).toBeVisible();
  await save.click();
  await expect(page.getByRole("button", { name: active.title + " 관심 경매 해제" })).toHaveAttribute("aria-pressed", "true");

  await product.click();
  await expect(page.getByRole("button", { name: active.title + " 관심 경매 해제" })).toHaveAttribute("aria-pressed", "true");
  await page.getByRole("link", { name: "마이페이지" }).click();
  const menu = page.getByRole("navigation", { name: "마이페이지 메뉴" });
  await menu.getByRole("link", { name: "관심 경매", exact: true }).click();
  const list = page.getByRole("list", { name: "저장한 경매" });
  await expect(list.getByRole("listitem")).toHaveCount(2);
  await expect(list.getByText("낙찰 확정", { exact: true })).toBeVisible();
  await expect.poll(() => list.locator("img").last().evaluate((image: HTMLImageElement) => image.naturalWidth)).toBeGreaterThan(0);

  await page.reload();
  await expect(page).toHaveURL(app + "/login");
  await submitNativeLogin(page);
  await page.getByRole("link", { name: "마이페이지" }).click();
  await menu.getByRole("link", { name: "관심 경매", exact: true }).click();
  await expect(list.getByRole("listitem")).toHaveCount(2);
  await page.getByRole("combobox", { name: "경매 상태" }).selectOption("SOLD");
  await expect(list.getByRole("listitem")).toHaveCount(1);
  await list.getByRole("button", { name: ended.title + " 관심 경매 해제" }).click();
  await expect(page.getByText("이 상태에 해당하는 경매가 없습니다.")).toBeVisible();
  await page.getByRole("combobox", { name: "경매 상태" }).selectOption("");
  await expect(list.getByRole("listitem")).toHaveCount(1);
  await list.getByRole("button", { name: active.title + " 관심 경매 해제" }).click();
  await expect(page.getByText("아직 저장한 경매가 없습니다.")).toBeVisible();
});
