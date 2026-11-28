import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { Check, X } from 'lucide-react';
import { BEAM_EVENT, isFinal, type BeamUpdate } from '../lib/beam';
import { PlatformIcon } from './DevicesPanel';

type Mode = 'intro' | 'compact' | 'expanded' | 'leaving';

const HOLD_INTRO = 2600; // ms the island stays open after connecting
const HOLD_RESULT = 2800; // ms the result stays up before the island goes away

function line(b: BeamUpdate, compact: boolean): string {
  const pct = b.progress != null && b.progress > 0 ? ` · ${Math.round(b.progress * 100)}%` : '';
  switch (b.status) {
    case 'preparing':
      return `Getting ready${pct}`;
    case 'connecting':
      return b.detail || 'Connecting…';
    case 'waiting':
      return compact ? 'Waiting to accept…' : 'Connected · waiting for them to accept';
    case 'incoming':
      return b.detail || 'Wants to send you something';
    case 'transferring':
      return (b.detail || (b.dir === 'out' ? 'Sending' : 'Receiving')) + pct;
    case 'done':
      return b.detail || (b.dir === 'out' ? 'Delivered' : 'Received');
    case 'declined':
      return 'Refused';
    case 'failed':
      return b.detail || "Didn't go through";
    default:
      return '';
  }
}

// A stable, friendly colour per device name for the avatar.
function hue(name: string) {
  let h = 0;
  for (let i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) % 360;
  return h;
}

function Ring({ value }: { value: number }) {
  const r = 9;
  const c = 2 * Math.PI * r;
  return (
    <svg className="beam-ring" viewBox="0 0 24 24" width="24" height="24" aria-hidden>
      <circle cx="12" cy="12" r={r} className="beam-ring-track" />
      <circle
        cx="12"
        cy="12"
        r={r}
        className="beam-ring-bar"
        strokeDasharray={c}
        strokeDashoffset={c * (1 - Math.min(Math.max(value, 0), 1))}
      />
    </svg>
  );
}

function buzz(ms: number) {
  try {
    navigator.vibrate?.(ms);
  } catch {
    /* not supported */
  }
}

/** Renders the connect animation and the status island. Mount once, near the app root. */
export function BeamHost() {
  const [b, setB] = useState<BeamUpdate | null>(null);
  const [mode, setMode] = useState<Mode>('intro');
  const [flash, setFlash] = useState(0); // bumps replay the glow
  const [wave, setWave] = useState(0); // bumps replay the light wave
  const cur = useRef<BeamUpdate | null>(null);
  const timer = useRef<number>();

  useEffect(() => {
    const later = (fn: () => void, ms: number) => {
      window.clearTimeout(timer.current);
      timer.current = window.setTimeout(fn, ms);
    };
    const leave = () => {
      setMode('leaving');
      later(() => {
        cur.current = null;
        setB(null);
      }, 480);
    };
    const on = (e: Event) => {
      const u = (e as CustomEvent<BeamUpdate>).detail;
      let prev = cur.current;
      // "Phones touched" plays first; the transfer it starts continues the same island.
      if (prev && prev.id.startsWith('touch-') && !isFinal(prev.status) && !u.id.startsWith('touch-')) {
        prev = { ...prev, id: u.id };
      }
      if (prev && prev.id !== u.id && isFinal(u.status) && !isFinal(prev.status)) return; // don't let an old result interrupt
      cur.current = u;
      setB(u);

      if (!prev || prev.id !== u.id) {
        if (u.status === 'cancelled') {
          cur.current = null;
          setB(null);
          return;
        }
        // New transfer: the full intro.
        setFlash((n) => n + 1);
        setWave((n) => n + 1);
        setMode('intro');
        buzz(18);
        if (isFinal(u.status)) later(leave, HOLD_RESULT + 600);
        else later(() => setMode('compact'), HOLD_INTRO);
        return;
      }
      if (u.status === prev.status) return; // just progress
      if (u.status === 'cancelled') {
        leave();
        return;
      }
      if (isFinal(u.status)) {
        if (u.status === 'done') {
          setFlash((n) => n + 1);
          buzz(28);
        }
        setMode('expanded');
        later(leave, HOLD_RESULT);
        return;
      }
      // The other side answered: open up briefly so it's noticed.
      if (u.status === 'transferring' && (prev.status === 'waiting' || prev.status === 'incoming')) {
        setFlash((n) => n + 1);
        setMode('expanded');
        later(() => setMode('compact'), 1600);
      }
    };
    window.addEventListener(BEAM_EVENT, on);
    // The NFC service on this phone says another phone just touched it.
    let touchTimer: number | undefined;
    const touched = () => {
      const id = `touch-${Date.now()}`;
      on(new CustomEvent(BEAM_EVENT, { detail: { id, dir: 'in', name: 'Phone touched', platform: 'android', status: 'connecting', detail: 'Connecting by touch…' } }));
      window.clearTimeout(touchTimer);
      touchTimer = window.setTimeout(() => {
        if (cur.current?.id === id) on(new CustomEvent(BEAM_EVENT, { detail: { ...cur.current, status: 'cancelled' } }));
      }, 15000);
    };
    window.addEventListener('ferry-touched', touched);
    return () => {
      window.removeEventListener(BEAM_EVENT, on);
      window.removeEventListener('ferry-touched', touched);
      window.clearTimeout(touchTimer);
      window.clearTimeout(timer.current);
    };
  }, []);

  if (!b) return null;
  const busy = !isFinal(b.status);
  const showRing = busy && (b.status === 'transferring' || b.status === 'preparing') && (b.progress ?? 0) > 0;
  const tone = b.status === 'done' ? 'ok' : b.status === 'failed' || b.status === 'declined' ? 'bad' : '';
  const text = line(b, mode === 'compact');

  return createPortal(
    <div className="beam" data-mode={mode} data-tone={tone}>
      {flash ? <div key={`g${flash}`} className={`beam-glow${tone ? ' ' + tone : ''}`} /> : null}
      {wave ? <div key={`w${wave}`} className="beam-wave" /> : null}
      <div className="beam-island" role="status" aria-live="polite">
        <span className="beam-avatar" style={{ ['--h' as any]: hue(b.name) }} aria-hidden>
          <span className="beam-initial">{(b.name.trim()[0] || '?').toUpperCase()}</span>
          <span className="beam-plat">
            <PlatformIcon platform={b.platform || ''} size={11} />
          </span>
        </span>
        <span className="beam-text">
          <b className="ellipsis">{b.name}</b>
          <small className="ellipsis">{text}</small>
        </span>
        <span className="beam-end" aria-hidden>
          {b.status === 'done' ? (
            <span className="beam-badge ok">
              <Check size={16} strokeWidth={3} />
            </span>
          ) : b.status === 'failed' || b.status === 'declined' ? (
            <span className="beam-badge bad">
              <X size={16} strokeWidth={3} />
            </span>
          ) : showRing ? (
            <Ring value={b.progress ?? 0} />
          ) : (
            <span className="beam-dots">
              <i />
              <i />
              <i />
            </span>
          )}
        </span>
      </div>
    </div>,
    document.body,
  );
}
