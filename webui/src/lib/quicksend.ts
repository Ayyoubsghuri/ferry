import type { PickedFile } from './upload';

/** A send started outside the Send screen (dropping on the island). The Send screen picks it up. */
export interface QuickSend {
  files: PickedFile[];
  text: string;
  deviceId?: string; // send straight to this device
  share?: boolean; // open the system share sheet (AirDrop / Quick Share)
}

let pending: QuickSend | null = null;
export const QUICK_EVENT = 'ferry-quick-send';

export function quickSend(q: QuickSend) {
  pending = q;
  window.dispatchEvent(new Event('ferry-show-send'));
  window.dispatchEvent(new Event(QUICK_EVENT));
}

export function takeQuickSend(): QuickSend | null {
  const q = pending;
  pending = null;
  return q;
}
