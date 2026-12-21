export const listingHistoryStates = {
  SCHEDULED: { label: "예정", tone: "neutral" },
  ACTIVE: { label: "진행 중", tone: "info" },
  FINALIZING: { label: "마감 처리 중", tone: "warning" },
  SOLD: { label: "낙찰 확정", tone: "success" },
  UNSOLD: { label: "유찰", tone: "neutral" },
  CANCELLED: { label: "취소", tone: "neutral" },
} as const;
