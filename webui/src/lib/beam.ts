/**
 * The "beam" is the connect animation that plays when two devices start a transfer:
 * a glow blooms from the top of the screen, a wave of light runs down it, and a black
 * island expands at the top showing who you're connected to and how it's going.
 *
 * Any part of the UI can drive it with beam(); <BeamHost/> renders it.
 */
export type BeamStatus =
  | 'preparing' // sender is still reading / uploading its own files
  | 'connecting'
  | 'waiting' // other side hasn't answered yet
  | 'incoming' // someone wants to send to us
  | 'transferring'
  | 'done'
  | 'declined'
  | 'failed'
  | 'cancelled';

export interface BeamUpdate {
  id: string; // one id per transfer; a new id replays the intro
  dir: 'out' | 'in';
  name: string; // the other device
  platform?: string;
  status: BeamStatus;
  progress?: number; // 0..1
  detail?: string;
}

export const BEAM_EVENT = 'ferry-beam';

export function beam(u: BeamUpdate) {
  window.dispatchEvent(new CustomEvent<BeamUpdate>(BEAM_EVENT, { detail: u }));
}

export const isFinal = (s: BeamStatus) => s === 'done' || s === 'declined' || s === 'failed' || s === 'cancelled';
