import { expect, test, type Locator, type Page, type Route } from "@playwright/test";
import { auctionPhoto, auctionPhotoWidth } from "../e2e-fixtures/auction-photo";

const title = "회귀 테스트 카메라";
const comparisonKeyword = "빈티지 디지털 카메라";
const auction = {
  productId: "photo-fixture", auctionId: "test-camera", title, categoryId: "DIGITAL",
  currentPrice: 32_000, status: "ACTIVE", endsAt: "2026-12-01T12:30:00Z",
  auctionVersion: 3, hasThumbnail: true, outcome: null, finalPrice: null,
};

const token = "header." + Buffer.from(JSON.stringify({
  sub: "10000000-0000-4000-8000-000000000001", iss: "https://issuer.fixture.test/pool",
})).toString("base64url") + ".fixture";
const authorization = `Bearer ${token}`;
const cors = { "access-control-allow-origin": "*", "access-control-allow-methods": "GET, POST, PUT, OPTIONS",
  "access-control-allow-headers": "authorization, content-type, idempotency-key" };

async function fulfill(route: Route, options: Parameters<Route["fulfill"]>[0]) {
  return route.fulfill({ ...options, headers: { ...cors, ...options?.headers } });
}

async function mockRoute(page: Page, pattern: string, handler: (route: Route) => void | Promise<void>) {
  await page.route(pattern, route => route.request().method() === "OPTIONS"
    ? fulfill(route, { status: 204 }) : handler(route));
}

async function fixture(page: Page) {
  await mockRoute(page, "https://login.fixture.test/oauth2/authorize?*", route => {
    const url = new URL(route.request().url());
    const callback = new URL(url.searchParams.get("redirect_uri")!);
    callback.searchParams.set("code", "fixture-code");
    callback.searchParams.set("state", url.searchParams.get("state")!);
    return route.fulfill({ status: 302, headers: { location: callback.href } });
  });
  await mockRoute(page, "https://login.fixture.test/oauth2/token", route =>
    fulfill(route, { json: { access_token: token, token_type: "Bearer", expires_in: 3600 } }));
  await page.clock.setFixedTime(new Date("2026-12-01T12:12:00Z"));
  const comparisonAuctions = Array.from({ length: 100 }, (_, index) => ({
    ...auction,
    productId: `camera-${index + 1}`,
    auctionId: `camera-${index + 1}`,
    title: `${comparisonKeyword} ${index + 1}번${index === 1 ? " 스트랩과 정품 케이스 포함" : ""}`,
    currentPrice: 30_000 + index * 500,
    endsAt: new Date(Date.parse(auction.endsAt) + index * 60_000).toISOString(),
    hasThumbnail: index !== 4,
  }));
  const comparisonCursors: Array<string | null> = [];
  let searchUnavailable = true;
  const subscriptions = new Map<string, (payload: unknown) => void>();
  await page.routeWebSocket("**/ws", socket => {
    socket.onMessage(frame => {
      const text = String(frame);
      if (text.startsWith("CONNECT\n")) socket.send("CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0");
      if (text.startsWith("SUBSCRIBE\n")) {
        const destination = /^destination:(.+)$/m.exec(text)?.[1];
        const id = /^id:(.+)$/m.exec(text)?.[1];
        if (destination && id) subscriptions.set(destination, payload =>
          socket.send(`MESSAGE\ndestination:${destination}\nsubscription:${id}\nmessage-id:fixture\n\n${JSON.stringify(payload)}\0`));
      }
    });
  });
  await mockRoute(page, "**/api/v1/**", async route => {
    const url = new URL(route.request().url());
    if (url.pathname === "/api/v1/listings/search") {
      const q = url.searchParams.get("q");
      if (q === comparisonKeyword) {
        const cursor = url.searchParams.get("cursor");
        comparisonCursors.push(cursor);
        const offset = cursor ? Number(cursor) : 0;
        return fulfill(route, { json: {
          items: comparisonAuctions.slice(offset, offset + 20),
          nextCursor: offset + 20 < comparisonAuctions.length ? String(offset + 20) : null,
        } });
      }
      if (q === "재시도" && searchUnavailable) {
        return fulfill(route, { status: 503, json: {} });
      }
      return fulfill(route, { json: { items: q === "빈 결과" ? [] : [auction], nextCursor: null } });
    }
    const matchedAuction = comparisonAuctions.find(item => url.pathname === `/api/v1/auctions/${item.auctionId}`);
    if (matchedAuction) return fulfill(route, { json: { ...matchedAuction, serverTime: "2026-12-01T12:11:30Z" } });
    if (/^\/api\/v1\/auctions\/camera-\d+\/images\/thumbnail$/.test(url.pathname)) {
      return fulfill(route, { contentType: auctionPhoto.mimeType, body: auctionPhoto.buffer });
    }
    if (url.pathname === "/api/v1/auctions/test-camera") {
      return fulfill(route, { json: { ...auction, serverTime: "2026-12-01T12:11:30Z" } });
    }
    if (url.pathname === "/api/v1/auctions/test-camera/images") return fulfill(route, { json: { imageIds: ["front", "back"] } });
    if (/^\/api\/v1\/auctions\/test-camera\/images\/(thumbnail|front|back)$/.test(url.pathname)) {
      return fulfill(route, { contentType: auctionPhoto.mimeType, body: auctionPhoto.buffer });
    }
    return fulfill(route, { status: url.pathname.endsWith("/failed") ? 503 : 404, json: {} });
  });
  return { recoverSearch: () => { searchUnavailable = false; }, comparisonCursors, subscriptions };
}

async function noHorizontalOverflow(page: Page) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)).toBe(0);
}

async function visibleFocus(control: Locator) {
  await expect(control).toBeFocused();
  await expect(control).toHaveCSS("outline-width", "2px");
  await expect(control).toHaveCSS("outline-style", "solid");
  expect(await control.evaluate(element => {
    const bounds = element.getBoundingClientRect();
    const x = (bounds.left + bounds.right) / 2;
    const y = (bounds.top + bounds.bottom) / 2;
    return element.contains(document.elementFromPoint(x, y));
  })).toBe(true);
}

for (const width of [320, 390, 768, 1280]) {
  test(`${width}px: 홈·검색·상세·로그인·출품·404에서 포커스와 가로 폭을 유지한다`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 900 });
    await fixture(page);
    await page.goto("/");
    const homeSearch = page.getByRole("search", { name: "홈 상품 검색" });
    await expect(homeSearch).toBeVisible();
    await noHorizontalOverflow(page);
    await homeSearch.getByRole("searchbox").fill("카메라");
    await page.keyboard.press("Tab");
    const search = homeSearch.getByRole("button", { name: "검색" });
    await visibleFocus(search);
    expect((await search.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    await page.keyboard.press("Enter");
    const titleLink = page.getByRole("link", { name: title });
    await expect(titleLink).toBeVisible();
    await noHorizontalOverflow(page);
    if (width < 900) {
      const toggle = page.getByRole("button", { name: "검색 조건", exact: true });
      await expect(page.getByLabel("카테고리")).toBeHidden();
      await toggle.press("Enter");
      await expect(toggle).toHaveAttribute("aria-expanded", "true");
      await page.keyboard.press("Tab");
      await visibleFocus(page.getByLabel("카테고리"));
      await page.keyboard.press("Shift+Tab");
      await expect(toggle).toBeFocused();
      await toggle.press("Space");
    }
    await titleLink.press("Enter");
    const header = page.getByRole("banner");
    await expect(header).toHaveCSS("border-top-width", width < 768 ? "4px" : "6px");
    const headerSearch = header.getByRole("search", { name: "전체 경매 검색" });
    const headerInput = headerSearch.getByRole("searchbox");
    const headerSubmit = headerSearch.getByRole("button", { name: "검색" });
    await headerInput.focus();
    await page.keyboard.press("Tab");
    await visibleFocus(headerSubmit);
    expect((await headerSubmit.boundingBox())!.width).toBeGreaterThanOrEqual(44);
    expect(await headerInput.evaluate(input => getComputedStyle(input).borderTopLeftRadius)).toBe("9999px");
    const gallery = page.getByRole("region", { name: "출품 사진" });
    const summary = page.getByRole("region", { name: "경매 정보" });
    await expect(gallery.getByRole("img", { name: `${title} 사진 1` })).toHaveJSProperty("naturalWidth", auctionPhotoWidth);
    await expect(summary.getByText("32,000원")).toBeVisible();
    await expect(summary.getByText("남은 시간 18분")).toBeVisible();
    await expect(summary.locator("time")).toHaveAttribute("datetime", auction.endsAt);
    const photoBox = (await gallery.boundingBox())!;
    const tradeBox = (await summary.boundingBox())!;
    expect(width < 1024 ? photoBox.y < tradeBox.y : photoBox.x < tradeBox.x && photoBox.y === tradeBox.y).toBe(true);
    const priceBox = (await summary.getByText("32,000원").boundingBox())!;
    const deadlineBox = (await summary.getByText("남은 시간 18분").boundingBox())!;
    const actionBox = (await summary.getByRole("link", { name: "로그인하고 입찰하기" }).boundingBox())!;
    expect(priceBox.y < deadlineBox.y && deadlineBox.y < actionBox.y).toBe(true);
    await noHorizontalOverflow(page);
    await gallery.getByRole("button", { name: "사진 1 보기" }).focus();
    await page.keyboard.press("Tab");
    const next = gallery.getByRole("button", { name: "사진 2 보기" });
    await visibleFocus(next);
    await page.keyboard.press("Enter");
    await expect(next).toHaveAttribute("aria-pressed", "true");
    await expect(gallery.getByRole("img", { name: `${title} 사진 2` })).toHaveJSProperty("naturalWidth", auctionPhotoWidth);
    if (width === 390 || width === 1280) {
      await testInfo.attach(`detail-${width}`, {
        body: await page.screenshot({ fullPage: true, type: "jpeg", quality: 84 }),
        contentType: "image/jpeg",
      });
    }
    await summary.getByRole("link", { name: "로그인하고 입찰하기" }).press("Enter");
    const login = page.getByRole("button", { name: "로그인 계속하기" });
    await expect(login).toBeVisible();
    await expect(page.getByRole("banner")).toHaveCSS("border-top-width", width < 768 ? "4px" : "6px");
    await noHorizontalOverflow(page);
    await login.click();
    await expect(page.getByRole("button", { name: "로그아웃" })).toBeVisible();
    await page.getByRole("banner").getByRole("link", { name: "상품 등록" }).click();
    await expect(page.getByRole("heading", { name: "상품 등록" })).toBeVisible();
    await noHorizontalOverflow(page);
    await page.getByRole("button", { name: "상품 등록", exact: true }).press("Enter");
    const picker = page.getByLabel("사진 추가");
    await expect(picker).toBeFocused();
    await expect(page.locator(".listing-photo-picker")).toHaveCSS("outline-width", "2px");
    await expect(picker).toHaveAccessibleDescription(/이미지는 1장 이상 10장 이하/);
    await expect(page.getByLabel("상품 제목")).toHaveAccessibleDescription(/제목은 2자 이상/);
    await page.goto("/unknown");
    await expect(page.getByRole("heading", { name: "페이지를 찾을 수 없습니다" })).toBeVisible();
    await noHorizontalOverflow(page);
  });
}

test("입찰 재시도·승인·거절과 공개 종료·개인 낙찰 결과를 구분한다", async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1280, height: 900 });
  const { subscriptions } = await fixture(page);
  let snapshot = { ...auction, outcome: null as string | null, finalPrice: null as number | null };
  const bidRequests: Array<{ key: string | null; actor: string | null; body: unknown }> = [];
  await mockRoute(page, "**/api/v1/auctions/test-camera", route => fulfill(route, { json: snapshot }));
  await mockRoute(page, "**/api/v1/auctions/test-camera/bid-requests", async route => {
    const request = route.request();
    bidRequests.push({
      key: await request.headerValue("Idempotency-Key"),
      actor: await request.headerValue("Authorization"),
      body: request.postDataJSON(),
    });
    return bidRequests.length === 1 ? fulfill(route, { status: 503, json: {} })
      : fulfill(route, { status: 202, json: { bidRequestId: `bid-${bidRequests.length}`, status: "RECEIVED" } });
  });
  let outcomeAvailable = false;
  await mockRoute(page, "**/api/v1/me/auctions/test-camera/outcome", async route => {
    expect(await route.request().headerValue("Authorization")).toBe(authorization);
    return outcomeAvailable ? fulfill(route, { json: { auctionId: auction.auctionId, outcome: "WON" } })
      : fulfill(route, { status: 503, json: {} });
  });

  await page.goto("/login");
  await page.getByRole("button", { name: "로그인 계속하기" }).click();
  await expect(page).toHaveURL(/\/$/);
  await page.getByRole("search", { name: "홈 상품 검색" }).getByRole("searchbox").press("Enter");
  await page.getByRole("link", { name: title }).click();
  const info = page.getByRole("region", { name: "경매 정보" });
  const form = info.getByRole("form", { name: "입찰 요청" });
  const amount = form.getByLabel("입찰 금액");
  const feedback = form.getByRole("region", { name: "내 입찰 요청 상태" });
  const privateDestination = "/user/queue/bid-results";
  const publicDestination = "/topic/auctions/test-camera";
  await expect.poll(() => subscriptions.has(privateDestination) && subscriptions.has(publicDestination)).toBe(true);
  const publishBid = (id: string, decision: "ACCEPTED" | "REJECTED", reason: string | null) =>
    subscriptions.get(privateDestination)!({
      type: "bid.result", auctionId: auction.auctionId, bidRequestId: id, decision, reason,
      auctionVersion: snapshot.auctionVersion, currentPrice: snapshot.currentPrice, endsAt: snapshot.endsAt,
      isHighestBidder: decision === "ACCEPTED",
    });
  const submit = async () => {
    await form.getByRole("button", { name: "입찰 내용 확인" }).click();
    await expect(form.getByRole("heading", { name: "제출할 입찰" })).toBeFocused();
    await form.getByRole("button", { name: "입찰 요청" }).click();
  };

  await amount.fill("35000");
  await submit();
  await expect(feedback.getByRole("alert")).toContainText("같은 내용으로 다시 시도");
  await expect(amount).toHaveValue("35000");
  await submit();
  await expect(feedback.getByRole("status")).toContainText("요청 번호: bid-2");
  expect(bidRequests[0]).toEqual(bidRequests[1]);
  expect(bidRequests[1]).toMatchObject({ actor: authorization, body: { bidKind: "DIRECT", amount: 35000 } });
  expect(bidRequests[1].key).toBeTruthy();
  publishBid("bid-2", "ACCEPTED", null);
  await expect(feedback.getByRole("status")).toContainText("이 요청 처리 당시 최고 입찰자였습니다.");
  await expect(info.getByText("32,000원")).toBeVisible();

  snapshot = { ...snapshot, currentPrice: 35000, auctionVersion: 4, endsAt: "2026-12-01T12:35:00Z" };
  subscriptions.get(publicDestination)!({ type: "auction.updated", auctionId: auction.auctionId, auctionVersion: 4 });
  await expect(info.getByText("35,000원")).toBeVisible();
  await expect(info.locator("time")).toHaveAttribute("datetime", snapshot.endsAt);

  await amount.fill("34000");
  await submit();
  await expect(feedback.getByRole("status")).toContainText("요청 번호: bid-3");
  expect(bidRequests[2].key).not.toBe(bidRequests[1].key);
  publishBid("bid-3", "REJECTED", "BID_TOO_LOW");
  await expect(feedback.getByRole("alert")).toContainText("입찰 금액이 낮습니다.");

  snapshot = { ...snapshot, status: "ENDED", outcome: "SOLD", finalPrice: 35000, auctionVersion: 5 };
  subscriptions.get(publicDestination)!({ type: "auction.ended", auctionId: auction.auctionId, auctionVersion: 5 });
  await expect(form).toHaveCount(0);
  const publicResult = info.getByRole("region", { name: "공개 경매 결과" });
  const myResult = info.getByRole("region", { name: "본인 입찰 결과" });
  await expect(publicResult).toContainText("낙찰 · 35,000원");
  await expect(myResult.getByRole("alert")).toContainText("본인 결과를 불러오지 못했습니다.");
  outcomeAvailable = true;
  await myResult.getByRole("button", { name: "본인 결과 재조회" }).click();
  await expect(myResult).toContainText("내가 낙찰받았습니다.");
  await expect(publicResult).not.toContainText("내가 낙찰받았습니다.");
  await noHorizontalOverflow(page);
  await testInfo.attach("detail-result-1280", {
    body: await page.screenshot({ type: "jpeg", quality: 85 }),
    contentType: "image/jpeg",
  });
});

const comparisonQuery = "/listings?" + new URLSearchParams({ q: comparisonKeyword, categoryId: "DIGITAL", sort: "PRICE_ASC" });

test.describe("출품 화면", () => {
  test.use({ timezoneId: "Asia/Tokyo" });

  for (const width of [390, 1280]) {
    test(`${width}px: 사진·경매 시각을 보존하고 실패한 요청만 재시도한다`, async ({ page }, testInfo) => {
      await page.setViewportSize({ width, height: 900 });
      await fixture(page);
      const uploaded: string[] = [];
      let detailPresigns = 0;
      await mockRoute(page, "**/api/v1/uploads/presign", route => {
        const { contentLength } = route.request().postDataJSON();
        const uploadId = contentLength === auctionPhoto.buffer.length ? "cover" : `detail-${++detailPresigns}`;
        return fulfill(route, { json: {
          uploadId, objectKey: uploadId, uploadUrl: new URL(`/fixture-uploads/${uploadId}`, route.request().url()).href,
          requiredHeaders: { "Content-Type": auctionPhoto.mimeType },
        } });
      });
      await mockRoute(page, "**/fixture-uploads/*", route => {
        const uploadId = new URL(route.request().url()).pathname.split("/").at(-1)!;
        uploaded.push(uploadId);
        return fulfill(route, { status: uploadId === "detail-1" ? 503 : 200 });
      });
      const submissions: Array<{ body: unknown; key: string | null; actor: string | null }> = [];
      const registeredAuction = {
        ...auction, auctionId: "3d777e5e-e42a-4663-93b6-3ea67309c847", productId: "0b081481-9229-4f3a-9d88-6e77f3c83607",
      };
      await mockRoute(page, `**/api/v1/auctions/${registeredAuction.auctionId}`, route => fulfill(route, { json: registeredAuction }));
      await mockRoute(page, "**/api/v1/listings", async route => {
        const request = route.request();
        submissions.push({ body: request.postDataJSON(), key: await request.headerValue("Idempotency-Key"), actor: await request.headerValue("Authorization") });
        return submissions.length === 1 ? fulfill(route, { status: 503, json: {} })
          : fulfill(route, { status: 201, json: {
            auctionId: registeredAuction.auctionId, productId: registeredAuction.productId, status: "SCHEDULED",
          } });
      });

      await page.goto("/login");
      await page.getByRole("button", { name: "로그인 계속하기" }).click();
      await expect(page.getByRole("button", { name: "로그아웃" })).toBeVisible();
      await page.getByRole("banner").getByRole("link", { name: "상품 등록" }).click();
      const form = page.getByRole("form", { name: "상품 등록" });
      const heading = form.getByRole("heading", { name: "상품 사진" });
      const photos = form.getByRole("list", { name: "출품 사진" });
      const picker = form.getByLabel("사진 추가");
      const start = form.getByLabel("시작 시각 (UTC)");
      const end = form.getByLabel("마감 시각 (UTC)");
      const submit = form.getByRole("button", { name: "상품 등록" });
      await expect(form.getByRole("group", { name: "경매 조건" })).toHaveAccessibleDescription(/날짜와 시·분을 UTC/);
      const startBox = (await start.boundingBox())!;
      const endBox = (await end.boundingBox())!;
      const headingBox = (await heading.boundingBox())!;
      const photoBox = (await photos.boundingBox())!;
      expect(width < 768 ? startBox.y < endBox.y && headingBox.y < photoBox.y : startBox.x < endBox.x && headingBox.x < photoBox.x).toBe(true);

      await form.getByLabel("상품 제목").fill(title);
      await form.getByLabel("상품 설명").fill("정상 동작하는 중고 카메라입니다.");
      await form.getByLabel("카테고리").selectOption("DIGITAL");
      await form.getByLabel("상품 상태").selectOption("GOOD");
      await form.getByLabel("시작가 (원)").fill("10000");
      await start.fill("2026-12-02T03:17");
      await end.fill("2026-12-02T09:41");
      await picker.setInputFiles([
        { ...auctionPhoto, name: "대표.jpg" },
        { ...auctionPhoto, name: "뒷면.jpg", buffer: Buffer.concat([auctionPhoto.buffer, Buffer.from([0])]) },
      ]);

      const cover = photos.getByRole("listitem").filter({ hasText: "대표 사진" });
      const back = photos.getByRole("listitem").filter({ hasText: "뒷면.jpg" });
      await expect(cover.getByRole("img", { name: "대표.jpg 미리보기" })).toHaveJSProperty("naturalWidth", auctionPhotoWidth);
      await expect(cover.getByText("업로드 완료")).toBeVisible();
      await expect(back.getByText("업로드 실패")).toBeVisible();
      await expect(end).toHaveValue("2026-12-02T09:41");
      await back.getByRole("button", { name: "뒷면.jpg 다시 시도" }).click();
      await expect(back.getByText("업로드 완료")).toBeVisible();
      expect([...uploaded].sort()).toEqual(["cover", "detail-1", "detail-2"]);
      await noHorizontalOverflow(page);
      await testInfo.attach(`seller-${width}`, {
        body: await page.screenshot({ fullPage: true, type: "jpeg", quality: 85 }),
        contentType: "image/jpeg",
      });

      await submit.click();
      await expect(form.getByText(/등록 결과를 아직 확인하지 못했어요/)).toBeVisible();
      await expect(start).toHaveValue("2026-12-02T03:17");
      await expect(end).toHaveValue("2026-12-02T09:41");
      await expect(cover.getByText("업로드 완료")).toBeVisible();
      await form.getByRole("button", { name: "같은 요청 다시 보내기" }).click();
      await form.getByRole("link", { name: "경매 상세 보기" }).click();
      await expect(page.getByRole("heading", { name: title })).toBeVisible();
      expect(submissions).toHaveLength(2);
      expect(submissions[0]).toEqual(submissions[1]);
      expect(submissions[0].key).toBeTruthy();
      expect(submissions[0]).toMatchObject({ actor: authorization, body: {
        startsAt: "2026-12-02T03:17:00Z", endsAt: "2026-12-02T09:41:00Z",
        images: [{ uploadId: "cover" }, { uploadId: "detail-2" }],
      } });
      expect(uploaded).toHaveLength(3);
    });
  }
});

for (const [width, columns] of [[320, 2], [390, 2], [899, 2], [900, 3], [1199, 3], [1200, 4], [1280, 4]]) {
  test(`${width}px: 여러 출품의 사진·가격·마감을 비교할 수 있다`, async ({ page }, testInfo) => {
    await page.setViewportSize({ width, height: 900 });
    await fixture(page);
    await page.goto(comparisonQuery);
    const results = page.getByRole("list", { name: "경매 상품" });
    const cards = results.getByRole("listitem");
    await expect(cards).toHaveCount(20);
    await expect(page.getByText("표시 중 20건")).toBeVisible();
    await noHorizontalOverflow(page);
    const firstRow = await cards.evaluateAll(elements => {
      const top = elements[0].getBoundingClientRect().top;
      return elements.filter(element => element.getBoundingClientRect().top === top).length;
    });
    expect(firstRow).toBe(columns);
    await expect(cards.first().getByRole("img")).toHaveJSProperty("naturalWidth", auctionPhotoWidth);
    const photo = (await cards.first().getByRole("img").boundingBox())!;
    const placeholder = (await cards.nth(4).getByText("사진 없음").locator("..").boundingBox())!;
    expect(photo.width).toBeCloseTo(photo.height, 0);
    expect(placeholder.width).toBeCloseTo(placeholder.height, 0);
    expect((await cards.first().getByText("30,000원").boundingBox())!.y)
      .toBeCloseTo((await cards.nth(1).getByText("30,500원").boundingBox())!.y, 0);
    if (columns === 4) {
      await expect(cards.nth(3).getByText("남은 시간 21분")).toBeInViewport();
    }
    if (width === 390 || width === 1280) {
      await testInfo.attach(`search-${width}`, {
        body: await page.screenshot({ type: "jpeg", quality: 85 }),
        contentType: "image/jpeg",
      });
    }
  });
}

test("상세에서 뒤로 가면 정렬·필터·다음 결과·읽던 위치가 복구된다", async ({ page }) => {
  const { comparisonCursors } = await fixture(page);
  await page.goto(comparisonQuery);
  await page.getByRole("button", { name: "다음 결과" }).click();
  await expect(page.getByText("표시 중 40건")).toBeVisible();
  const requestsBeforeDetail = [...comparisonCursors];
  expect(requestsBeforeDetail.at(-1)).toBe("20");
  const itemTitle = `${comparisonKeyword} 32번`;
  const item = page.getByRole("link", { name: itemTitle });
  await item.scrollIntoViewIfNeeded();
  const scrollY = await page.evaluate(() => window.scrollY);
  expect(scrollY).toBeGreaterThan(0);
  await item.click();
  await expect(page.getByRole("heading", { name: itemTitle })).toBeVisible();
  await page.goBack();
  await expect(page.getByText("표시 중 40건")).toBeVisible();
  await expect(page.getByLabel("정렬", { exact: true })).toHaveValue("PRICE_ASC");
  expect(new URL(page.url()).searchParams.get("categoryId")).toBe("DIGITAL");
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(scrollY);
  await expect(item).toBeInViewport();
  expect(comparisonCursors).toEqual(requestsBeforeDetail);
  const next = page.getByRole("button", { name: "다음 결과" });
  for (const count of [60, 80, 100]) {
    await next.click();
    await expect(page.getByText(`표시 중 ${count}건`)).toBeVisible();
  }
  await expect(next).toHaveCount(0);
  expect(comparisonCursors.slice(requestsBeforeDetail.length)).toEqual(["40", "60", "80"]);
});

test("공통 헤더에서 Enter로 검색해도 기존 검색 경로를 사용한다", async ({ page }) => {
  await fixture(page);
  await page.goto("/unknown");
  const search = page.getByRole("search", { name: "전체 경매 검색" });
  const input = search.getByRole("searchbox");
  await input.fill("카메라 + 렌즈");
  await input.press("Enter");
  await expect(page.getByRole("heading", { name: "상품 검색" })).toBeVisible();
  expect(new URL(page.url()).searchParams.get("q")).toBe("카메라 + 렌즈");
  await expect(page.getByRole("searchbox")).toHaveCount(1);
});

test("검색 빈 결과·일시 실패, 상세 404·일시 실패를 구분한다", async ({ page }) => {
  const { recoverSearch } = await fixture(page);
  await page.goto("/listings?q=" + encodeURIComponent("빈 결과"));
  await expect(page.getByText("조건에 맞는 상품이 없습니다.")).toBeVisible();
  await page.goto("/listings?q=" + encodeURIComponent("재시도"));
  await expect(page.getByRole("alert")).toHaveText(/검색 서비스를 일시적으로/);
  recoverSearch();
  await page.getByRole("button", { name: "다시 시도" }).press("Enter");
  await expect(page.getByRole("link", { name: title })).toBeVisible();
  await page.goto("/auctions/missing");
  await expect(page.getByRole("heading", { name: "경매를 찾을 수 없습니다" })).toBeVisible();
  await page.goto("/auctions/failed");
  await expect(page.getByRole("alert")).toHaveText("경매 정보를 불러오지 못했습니다.");
  await expect(page.getByRole("button", { name: "다시 조회" })).toBeVisible();
});
