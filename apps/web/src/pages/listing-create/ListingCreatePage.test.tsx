import { fixtureAccess } from "../../features/auth/test-member.fixture";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ListingCreatePage } from "./ListingCreatePage";

afterEach(() => { cleanup(); sessionStorage.clear(); vi.unstubAllGlobals(); });
const auctionId = "3d777e5e-e42a-4663-93b6-3ea67309c847";
const productId = "0b081481-9229-4f3a-9d88-6e77f3c83607";
const registrationId = "3255df07-9bea-4d4b-8ce7-859e8afec95a";
const receipt = { registrationId, productId, state: "PENDING" };
const legacyReply = () => Response.json({ auctionId, productId, status: "SCHEDULED" }, { status: 201 });

describe("ListingCreatePage", () => {
  it("previews photos in selection order and releases previews when removed", () => {
    const createObjectURL = vi.fn(() => "blob:preview");
    const revokeObjectURL = vi.fn();
    vi.stubGlobal("URL", Object.assign(class extends URL {}, { createObjectURL, revokeObjectURL }));
    const { unmount } = render(<ListingCreatePage />);
    const input = screen.getByLabelText("사진 추가");
    expect(input.compareDocumentPosition(screen.getByLabelText("상품 제목")) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();

    for (const name of ["front.png", "back.png"]) {
      fireEvent.change(input, { target: { files: [new File(["test"], name, { type: "image/png" })] } });
    }

    const [, first, second] = within(screen.getByRole("list", { name: "출품 사진" })).getAllByRole("listitem");
    expect(within(first!).getByText("대표 사진")).toBeVisible();
    expect(within(first!).getByRole("img", { name: "front.png 미리보기" })).toHaveAttribute("src", "blob:preview");
    expect(within(second!).queryByText("대표 사진")).not.toBeInTheDocument();
    fireEvent.click(within(first!).getByRole("button", { name: "front.png 삭제" }));
    expect(within(second!).getByText("대표 사진")).toBeVisible();
    expect(revokeObjectURL).toHaveBeenCalledTimes(1);
    unmount();
    expect(revokeObjectURL).toHaveBeenCalledTimes(2);
  });

  it("retries only a failed photo without replacing the successful one", async () => {
    const request = vi.fn<typeof fetch>().mockImplementation(async () => Response.json({
      uploadId: "upload", objectKey: "photo.png", uploadUrl: "https://storage.example.test/presigned",
      requiredHeaders: {},
    }));
    vi.stubGlobal("fetch", request);
    const upload = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(new Response(null, { status: 200 }))
      .mockResolvedValueOnce(new Response(null, { status: 503 }))
      .mockResolvedValueOnce(new Response(null, { status: 200 }));
    render(<ListingCreatePage apiBaseUrl="https://api.example.test" cognitoAccess={fixtureAccess("seller")} upload={upload} />);
    fireEvent.change(screen.getByLabelText("사진 추가"), { target: { files: [
      new File(["front"], "camera.png", { type: "image/png" }),
      new File(["back"], "camera.png", { type: "image/png" }),
    ] } });

    const [, first, second] = within(screen.getByRole("list", { name: "출품 사진" })).getAllByRole("listitem");
    expect(await within(first!).findByText("업로드 완료")).toBeVisible();
    expect(await within(second!).findByText("업로드 실패")).toBeVisible();
    expect(upload.mock.calls[0]![1]?.body).not.toBe(upload.mock.calls[1]![1]?.body);
    fireEvent.click(within(second!).getByRole("button", { name: "camera.png 다시 시도" }));
    expect(await within(second!).findByText("업로드 완료")).toBeVisible();
    expect(within(first!).getByText("대표 사진")).toBeVisible();
    expect(upload).toHaveBeenCalledTimes(3);
    expect(upload.mock.calls[2]![1]?.body).toBe(upload.mock.calls[1]![1]?.body);
  });

  it("rejects invalid files and an over-limit batch before making upload requests", () => {
    const request = vi.fn<typeof fetch>();
    vi.stubGlobal("fetch", request);
    render(<ListingCreatePage cognitoAccess={fixtureAccess("seller")} />);
    const input = screen.getByLabelText("사진 추가");
    fireEvent.change(input, { target: { files: [new File(["test"], "not-photo.txt", { type: "text/plain" })] } });
    expect(screen.getByRole("alert")).toHaveTextContent("JPEG·PNG·WebP");
    fireEvent.change(input, { target: { files: Array.from({ length: 11 }, () => new File(["test"], "photo.png", { type: "image/png" })) } });
    expect(screen.getByRole("alert")).toHaveTextContent("최대 10장");
    expect(request).not.toHaveBeenCalled();
  });

  it("shows accessible field errors instead of submitting an incomplete form", () => {
    render(<ListingCreatePage cognitoAccess={fixtureAccess("seller")} now={() => new Date("2026-11-12T00:00:00Z")} />);

    fireEvent.click(screen.getByRole("button", { name: "상품 등록" }));

    const title = within(screen.getByRole("group", { name: "상품 정보" })).getByLabelText("상품 제목");
    expect(title).toHaveAttribute("aria-invalid", "true");
    expect(title).toHaveAccessibleDescription("제목은 2자 이상 100자 이하여야 합니다.");
    expect(screen.getByLabelText("사진 추가")).toHaveFocus();
    expect(screen.getByLabelText("사진 추가")).toHaveAccessibleDescription(/이미지는 1장 이상 10장 이하/);
  });

  it("explains the shared UTC convention while leaving both dates editable to the minute", () => {
    render(<ListingCreatePage />);
    const schedule = screen.getByRole("group", { name: "경매 조건" });
    expect(schedule).toHaveAccessibleDescription(/시작과 마감.*날짜와 시·분.*UTC/);
    for (const label of ["시작 시각 (UTC)", "마감 시각 (UTC)"]) {
      const control = within(schedule).getByLabelText(label);
      expect(control).toHaveAttribute("type", "datetime-local");
      expect(control).toHaveAttribute("step", "60");
    }
  });

  it("authenticates presign and listing creation but not the object storage PUT", async () => {
    const token = "header." + btoa(JSON.stringify({
      sub: "11111111-1111-4111-8111-111111111111", iss: "https://issuer.example.test/pool",
    })).replace(/=+$/, "") + ".signature";
    const request = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(Response.json({
        uploadId: "upload-1", objectKey: "image.png", uploadUrl: "https://storage.example.test/presigned",
        requiredHeaders: { "Content-Type": "image/png", aUtHoRiZaTiOn: "never-forward", "X-Actor-Id": "local-id" },
      }))
      .mockResolvedValueOnce(legacyReply());
    vi.stubGlobal("fetch", request);
    const upload = vi.fn<typeof fetch>().mockResolvedValue(new Response(null, { status: 200 }));
    render(<MemoryRouter><ListingCreatePage apiBaseUrl="https://api.example.test" now={() => new Date("2030-01-01T00:00:00Z")}
      cognitoAccess={{ token: () => token, unauthorized: vi.fn() }} upload={upload} /></MemoryRouter>);

    await fillValidListing();
    fireEvent.click(screen.getByRole("button", { name: "상품 등록" }));
    expect(await screen.findByRole("link", { name: "경매 상세 보기" })).toHaveAttribute("href", `/auctions/${auctionId}`);
    expect(screen.getByRole("status")).toHaveTextContent("경매가 생성됐어요.");
    expect(JSON.parse(String(request.mock.calls[1]![1]?.body))).toMatchObject({ endsAt: "2030-01-03T21:37:00Z" });
    expect(request.mock.calls.map(([url]) => url)).toEqual([
      "https://api.example.test/api/v1/uploads/presign", "https://api.example.test/api/v1/listings",
    ]);
    for (const [, init] of request.mock.calls) {
      expect(new Headers(init?.headers).get("Authorization")).toBe("Bearer " + token);
    }
    expect(upload).toHaveBeenCalledWith("https://storage.example.test/presigned", expect.objectContaining({ method: "PUT", credentials: "omit" }));
    expect([...new Headers(upload.mock.calls[0]![1]?.headers)]).toEqual([["content-type", "image/png"]]);
  });

  it("does not resubmit in flight or after success and preserves the draft and key on retry", async () => {
    let resolveSubmission!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => { resolveSubmission = resolve; });
    const request = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(Response.json({
        uploadId: "upload-1", objectKey: "image.png", uploadUrl: "https://storage.example.test/presigned", requiredHeaders: {},
      }))
      .mockReturnValueOnce(pending)
      .mockResolvedValueOnce(legacyReply());
    vi.stubGlobal("fetch", request);
    const upload = vi.fn<typeof fetch>().mockResolvedValue(new Response(null, { status: 200 }));
    render(<MemoryRouter><ListingCreatePage apiBaseUrl="https://api.example.test" cognitoAccess={fixtureAccess("seller")}
      now={() => new Date("2030-01-01T00:00:00Z")} upload={upload} /></MemoryRouter>);
    await fillValidListing();
    const form = screen.getByRole("form", { name: "상품 등록" });
    fireEvent.submit(form);
    expect(screen.getByRole("button", { name: "등록 중…" })).toBeDisabled();
    expect(screen.getByLabelText("상품 제목")).toBeDisabled();
    fireEvent.submit(form);
    expect(request).toHaveBeenCalledTimes(2);

    resolveSubmission(new Response(null, { status: 503 }));
    expect(await screen.findByText(/등록 결과를 아직 확인하지 못했어요/)).toBeVisible();
    expect(screen.getByLabelText("상품 제목")).toHaveValue("경매 카메라");
    expect(screen.getByLabelText("마감 시각 (UTC)")).toHaveValue("2030-01-03T21:37");
    expect(screen.getByText("업로드 완료")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "같은 요청 다시 보내기" }));
    await screen.findByRole("link", { name: "경매 상세 보기" });
    fireEvent.submit(form);
    expect(request).toHaveBeenCalledTimes(3);
    expect(upload).toHaveBeenCalledTimes(1);
    const [, first, retry] = request.mock.calls;
    const firstKey = new Headers(first![1]?.headers).get("Idempotency-Key");
    expect(firstKey).toBeTruthy();
    expect(new Headers(retry![1]?.headers).get("Idempotency-Key")).toBe(firstKey);
    expect(retry![1]?.body).toBe(first![1]?.body);
  });

  it("keeps 202 pending without a link and recovers via GET only after reload", async () => {
    const request = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(Response.json({ uploadId: "photo", uploadUrl: "https://storage.example.test/signed", requiredHeaders: {} }))
      .mockResolvedValueOnce(Response.json(receipt, { status: 202 }))
      .mockResolvedValueOnce(new Response(null, { status: 404 }))
      .mockResolvedValueOnce(Response.json({ ...receipt, auctionId, state: "CREATED" }));
    vi.stubGlobal("fetch", request);
    const upload = vi.fn<typeof fetch>().mockResolvedValue(new Response(null, { status: 200 }));
    const page = (actor = "seller") => <MemoryRouter><ListingCreatePage apiBaseUrl="https://api.example.test"
      cognitoAccess={actor ? fixtureAccess(actor) : undefined} upload={upload} now={() => new Date("2030-01-01T00:00:00Z")} /></MemoryRouter>;
    const first = render(page());
    await fillValidListing();
    fireEvent.click(screen.getByRole("button", { name: "상품 등록" }));
    expect(await screen.findByText(/경매 생성 대기 중/)).toBeVisible();
    const key = new Headers(request.mock.calls[1]![1]?.headers).get("Idempotency-Key");
    expect(sessionStorage.length).toBe(1);
    expect(sessionStorage.getItem(sessionStorage.key(0)!)).toBe(key);
    expect(screen.queryByRole("link", { name: "경매 상세 보기" })).not.toBeInTheDocument();
    first.unmount();
    const other = render(page("other"));
    expect(screen.getByRole("button", { name: "상품 등록" })).toBeEnabled();
    expect(request).toHaveBeenCalledTimes(2);
    other.unmount();
    render(page());
    expect(await screen.findByText(/아직 조회되지 않아요/)).toBeVisible();
    expect(screen.queryByRole("button", { name: "같은 요청 다시 보내기" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "상태 다시 확인" }));
    expect(await screen.findByRole("link", { name: "경매 상세 보기" })).toHaveAttribute("href", `/auctions/${auctionId}`);
    for (const [url, init] of request.mock.calls.slice(2)) {
      expect(String(url)).toMatch(/\/api\/v1\/me\/listing-registration$/);
      expect(init?.method).toBe("GET");
      expect(new Headers(init?.headers).get("Idempotency-Key")).toBe(key);
    }
    expect(upload).toHaveBeenCalledTimes(1);
  });

  it.each([false, true])("lets the seller re-enter after persistent 404 with the original key (late original: %s)", async (late) => {
    let submissions = 0;
    const request = vi.fn<typeof fetch>().mockImplementation(async (input, init) => {
      if (String(input).endsWith("/uploads/presign"))
        return Response.json({ uploadId: crypto.randomUUID(), uploadUrl: "https://storage.example.test/signed", requiredHeaders: {} });
      if (init?.method === "GET") {
        return late && submissions >= 2 ? Response.json({ ...receipt, auctionId, state: "CREATED" })
          : new Response(null, { status: 404 });
      }
      if (++submissions === 1) throw new TypeError("no response");
      return late ? Response.json({ code: "IDEMPOTENCY_KEY_PAYLOAD_MISMATCH" }, { status: 409 })
        : Response.json({ ...receipt, auctionId, state: "CREATED" }, { status: 202 });
    });
    vi.stubGlobal("fetch", request);
    const upload = vi.fn<typeof fetch>().mockResolvedValue(new Response(null, { status: 200 }));
    const page = <MemoryRouter><ListingCreatePage apiBaseUrl="https://api.example.test"
      cognitoAccess={fixtureAccess("seller")} upload={upload} now={() => new Date("2030-01-01T00:00:00Z")} /></MemoryRouter>;
    const first = render(page);
    await fillValidListing();
    fireEvent.click(screen.getByRole("button", { name: "상품 등록" }));
    await screen.findByText(/등록 결과를 아직 확인하지 못했어요/);
    first.unmount();

    render(page);
    const continueButton = await screen.findByRole("button", { name: "같은 등록 이어서 입력" });
    fireEvent.click(continueButton);
    expect(submissions).toBe(1);
    await fillValidListing();
    fireEvent.change(screen.getByLabelText("상품 제목"), { target: { value: "다시 입력한 카메라" } });
    fireEvent.click(screen.getByRole("button", { name: "상품 등록" }));
    if (late) {
      await screen.findByText(/이 등록 키와 이전 요청 내용이 달라요/);
      await waitFor(() => expect(screen.getByRole("button", { name: "상태 다시 확인" })).toBeEnabled());
      fireEvent.click(screen.getByRole("button", { name: "상태 다시 확인" }));
    }
    expect(await screen.findByRole("link", { name: "경매 상세 보기" })).toHaveAttribute("href", `/auctions/${auctionId}`);
    const posts = request.mock.calls.filter(([path, init]) => String(path).endsWith("/listings") && init?.method === "POST");
    expect(posts).toHaveLength(2);
    expect(posts[1]?.[1]?.body).not.toBe(posts[0]?.[1]?.body);
    expect(new Headers(posts[1]![1]?.headers).get("Idempotency-Key"))
      .toBe(new Headers(posts[0]![1]?.headers).get("Idempotency-Key"));
  });
});

async function fillValidListing() {
  for (const [label, value] of [["상품 제목", "경매 카메라"], ["상품 설명", "정상 동작하는 카메라를 판매합니다."],
    ["카테고리", "DIGITAL"], ["상품 상태", "GOOD"], ["시작가 (원)", "10000"],
    ["시작 시각 (UTC)", "2030-01-02T00:00"], ["마감 시각 (UTC)", "2030-01-03T21:37"]] as const) {
    fireEvent.change(screen.getByLabelText(label), { target: { value } });
  }
  fireEvent.change(screen.getByLabelText("사진 추가"), {
    target: { files: [new File(["test"], "image.png", { type: "image/png" })] },
  });
  expect(await screen.findByText("업로드 완료")).toBeVisible();
}
