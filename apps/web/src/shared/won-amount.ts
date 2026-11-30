export const MIN_WON_AMOUNT = 10;
export const MAX_WON_AMOUNT = 1_000_000_000;
export const WON_AMOUNT_MESSAGE = "10원 이상 1,000,000,000원 이하의 정수를 입력하세요.";

export function parseWonAmount(raw: string): number | undefined {
  if (!/^\d+$/.test(raw)) return undefined;
  const amount = Number(raw);
  return amount >= MIN_WON_AMOUNT && amount <= MAX_WON_AMOUNT ? amount : undefined;
}

export function exceedsBidCeiling(currentPrice: number): boolean {
  // A next bid can exceed the ceiling only in the top tier (50,000 won increment).
  return currentPrice > MAX_WON_AMOUNT - 50_000;
}
