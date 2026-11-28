import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { ClipboardCopy, Share, Upload } from 'lucide-react';
import { api, type Device } from '../lib/api';
import { filesFromDrop } from '../lib/upload';
import { quickSend } from '../lib/quicksend';
import { canSystemShare, shareLabel } from '../lib/share';
import { toast } from './common';
import { PlatformIcon } from './DevicesPanel';

type Target = { kind: 'device'; device: Device } | { kind: 'share' } | { kind: 'clipboard' } | { kind: 'here' };

function hue(name: string) {
  let h = 0;
  for (let i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) % 360;
  return h;
}

const MAX_DEVICES = 4;

/**
 * Drag files (or text) anywhere over Ferry and an island drops down from the top: let go
 * on a device to send straight to it, on AirDrop / Quick Share to open the share sheet, or
 * on the clipboard slot to put text on paired devices' clipboards.
 */
export function DropIsland({ owner }: { owner: boolean }) {
  const [open, setOpen] = useState(false);
  const [hasFiles, setHasFiles] = useState(true);
  const [devices, setDevices] = useState<Device[] | null>(null);
  const [over, setOver] = useState<string | null>(null);
  const depth = useRef(0);
  const hideTimer = useRef<number>();
  const shareOK = useRef(canSystemShare());

  useEffect(() => {
    const isDrag = (e: DragEvent) => {
      const t = Array.from(e.dataTransfer?.types || []);
      return t.includes('Files') || t.includes('text/plain');
    };
    const show = (e: DragEvent) => {
      if (!isDrag(e)) return;
      window.clearTimeout(hideTimer.current);
      // Safety net: some browsers never send the final dragleave.
      hideTimer.current = window.setTimeout(() => {
        depth.current = 0;
        setOpen(false);
      }, 4000);
    };
    const enter = (e: DragEvent) => {
      if (!isDrag(e)) return;
      depth.current++;
      if (depth.current === 1) {
        setHasFiles(Array.from(e.dataTransfer!.types).includes('Files'));
        setOpen(true);
        api
          .devices()
          .then((d) => setDevices([...d.paired.filter((p) => p.online), ...d.nearby].slice(0, MAX_DEVICES)))
          .catch(() => setDevices([]));
      }
      show(e);
    };
    const leave = (e: DragEvent) => {
      if (!isDrag(e)) return;
      depth.current = Math.max(0, depth.current - 1);
      if (depth.current === 0) setOpen(false);
    };
    const overFn = (e: DragEvent) => {
      if (!isDrag(e)) return;
      e.preventDefault(); // allow dropping anywhere; the Send drop area still handles its own drops
      show(e);
    };
    const end = () => {
      depth.current = 0;
      setOpen(false);
      setOver(null);
    };
    // Dropped outside the island and outside the Send drop area: add to the Send list.
    const drop = async (e: DragEvent) => {
      if (!isDrag(e)) return;
      e.preventDefault();
      end();
      if ((e.target as HTMLElement)?.closest?.('.drop, .drop-island')) return;
      const files = await filesFromDrop(e.dataTransfer!);
      const text = files.length ? '' : e.dataTransfer!.getData('text/plain');
      if (files.length || text) quickSend({ files, text });
    };
    window.addEventListener('dragenter', enter);
    window.addEventListener('dragleave', leave);
    window.addEventListener('dragover', overFn);
    window.addEventListener('drop', drop);
    window.addEventListener('dragend', end);
    return () => {
      window.removeEventListener('dragenter', enter);
      window.removeEventListener('dragleave', leave);
      window.removeEventListener('dragover', overFn);
      window.removeEventListener('drop', drop);
      window.removeEventListener('dragend', end);
      window.clearTimeout(hideTimer.current);
    };
  }, []);

  async function dropOn(t: Target, e: React.DragEvent) {
    e.preventDefault();
    e.stopPropagation();
    depth.current = 0;
    setOpen(false);
    setOver(null);
    const dt = e.dataTransfer;
    const textNow = dt.getData('text/plain');
    const files = await filesFromDrop(dt);
    const text = files.length ? '' : textNow;
    if (!files.length && !text) return;
    if (t.kind === 'clipboard') {
      try {
        const r = await api.clipboardSend({ text });
        toast(r.sent?.length ? `Copied to ${r.sent.join(', ')}` : 'No paired device took it');
      } catch (err: any) {
        toast(err.message);
      }
      return;
    }
    quickSend({
      files,
      text,
      deviceId: t.kind === 'device' ? t.device.id : undefined,
      share: t.kind === 'share',
    });
  }

  if (!open) return null;

  const slots: { key: string; target: Target; label: string; sub: string; icon: React.ReactNode; style?: React.CSSProperties }[] = [];
  for (const d of devices || []) {
    slots.push({
      key: d.id,
      target: { kind: 'device', device: d },
      label: d.name,
      sub: d.paired ? 'Paired' : d.platform === 'browser' ? 'Browser' : 'Nearby',
      icon: (
        <>
          <span className="drop-initial">{(d.name.trim()[0] || '?').toUpperCase()}</span>
          <span className="beam-plat">
            <PlatformIcon platform={d.platform} size={11} />
          </span>
        </>
      ),
      style: { ['--h' as any]: hue(d.name) },
    });
  }
  if (shareOK.current && hasFiles) {
    slots.push({ key: 'share', target: { kind: 'share' }, label: shareLabel(), sub: 'Share menu', icon: <Share size={20} /> });
  }
  if (owner && !hasFiles) {
    slots.push({ key: 'clip', target: { kind: 'clipboard' }, label: 'Clipboard', sub: 'Paired devices', icon: <ClipboardCopy size={20} /> });
  }

  return createPortal(
    <div className="drop-island" role="dialog" aria-label="Drop to send">
      <div className="drop-island-head">
        <Upload size={15} aria-hidden />
        {devices === null
          ? 'Looking for devices…'
          : slots.length
            ? 'Drop on a device to send'
            : 'No devices found. Drop anywhere to add to Send'}
      </div>
      {slots.length ? (
        <div className="drop-slots">
          {slots.map((s) => (
            <div
              key={s.key}
              className="drop-slot"
              data-over={over === s.key}
              onDragEnter={() => setOver(s.key)}
              onDragOver={(e) => {
                e.preventDefault();
                e.dataTransfer.dropEffect = 'copy';
                if (over !== s.key) setOver(s.key);
              }}
              onDragLeave={(e) => {
                if (!(e.currentTarget as HTMLElement).contains(e.relatedTarget as Node)) setOver((o) => (o === s.key ? null : o));
              }}
              onDrop={(e) => dropOn(s.target, e)}
            >
              <span className={`drop-slot-icon${s.target.kind === 'device' ? ' person' : ''}`} style={s.style}>
                {s.icon}
              </span>
              <b className="ellipsis">{s.label}</b>
              <small className="ellipsis">{s.sub}</small>
            </div>
          ))}
        </div>
      ) : null}
    </div>,
    document.body,
  );
}
