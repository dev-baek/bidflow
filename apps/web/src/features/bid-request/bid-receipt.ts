import { cognitoReceiptScope, isUuid } from "../../shared/cognito-storage-scope";

export type BidReceipt = Readonly<{ key: string; bidRequestId?: string }>;

export function bidReceiptSlot(api: string, auctionId: string, actorId?: string, token?: string) {
  const cognito = token ? cognitoReceiptScope(token) : undefined;
  const owner = cognito ? ["COGNITO", cognito.issuer, cognito.seller] : actorId ? ["LOCAL", actorId] : undefined;
  if (!owner) return undefined;
  const endpoint = new URL(api || "/", window.location.origin);
  return "bidflow:bid:v1:" + JSON.stringify([endpoint.origin + endpoint.pathname.replace(/\/+$/, ""), ...owner, auctionId]);
}

export function readBidReceipt(slot?: string): BidReceipt | undefined {
  if (!slot) return undefined;
  try {
    const saved = JSON.parse(sessionStorage.getItem(slot) ?? "null");
    if (isUuid(saved?.key) && (saved.bidRequestId === undefined || isUuid(saved.bidRequestId)))
      return { key: saved.key, bidRequestId: saved.bidRequestId };
  } catch { /* An invalid or inaccessible entry cannot identify an existing request. */ }
}

export function saveBidReceipt(slot: string | undefined, receipt: BidReceipt) {
  try {
    if (slot) sessionStorage.setItem(slot, JSON.stringify(receipt));
    return true;
  } catch { return false; }
}
