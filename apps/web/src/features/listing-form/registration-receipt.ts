export type RegistrationReceipt =
  | Readonly<{ state: "PENDING"; registrationId: string; productId: string }>
  | Readonly<{ state: "CREATED"; registrationId: string; productId: string; auctionId: string }>
  | Readonly<{ state: "REJECTED"; registrationId: string; productId: string; reasonCode: string }>;

const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const isId = (id: unknown): id is string => typeof id === "string" && uuid.test(id);

export function readRegistration(status: number, body: unknown, isPost: boolean) {
  if (typeof body !== "object" || body === null || Array.isArray(body)) return undefined;
  const item = body as Record<string, unknown>;
  if (isPost && status === 201 && isId(item.auctionId) && isId(item.productId) && item.status === "SCHEDULED") {
    return { kind: "LEGACY", auctionId: item.auctionId } as const;
  }
  if (status !== (isPost ? 202 : 200) || !isId(item.registrationId) || !isId(item.productId)) return undefined;
  const ids = { registrationId: item.registrationId, productId: item.productId };
  let receipt: RegistrationReceipt;
  if (item.state === "CREATED" && isId(item.auctionId) && !("reasonCode" in item)) {
    receipt = { ...ids, state: "CREATED", auctionId: item.auctionId };
  } else if (item.state === "REJECTED" && typeof item.reasonCode === "string" && !("auctionId" in item)) {
    receipt = { ...ids, state: "REJECTED", reasonCode: item.reasonCode };
  } else if (item.state === "PENDING" && !("auctionId" in item) && !("reasonCode" in item)) {
    receipt = { ...ids, state: "PENDING" };
  } else return undefined;
  return { kind: "CATALOG", receipt } as const;
}

export function sameReceipt(previous: RegistrationReceipt | undefined, next: RegistrationReceipt): boolean {
  return !previous || (previous.state === "PENDING" && previous.registrationId === next.registrationId
    && previous.productId === next.productId);
}

export function registrationSlot(apiBase: string, seller: string): string {
  const api = new URL(apiBase || "/", window.location.origin);
  return "bidflow:listing:v1:" + JSON.stringify([api.origin + api.pathname.replace(/\/+$/, ""), "LOCAL", seller]);
}

export const isRegistrationKey = isId;
