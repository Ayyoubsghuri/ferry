import { useCallback, useEffect, useRef, useState } from 'react';
import { ArrowUpFromLine, FolderUp, Plus, X, Send, Check, RefreshCw, Globe, Hash, WifiOff, Trash2, Share, Nfc } from 'lucide-react';
import { api, guestApi, type Device, type Me, type Outgoing, type TapInfo } from '../lib/api';
import { filesFromDrop, uploadAll, type PickedFile, type Progress } from '../lib/upload';
import { formatBytes, isAndroidApp, supportsFolderPick, takeAndroidShared } from '../lib/util';
import { KindIcon, Progress as Bar, QR, Sheet, toast } from './common';
import { beam, type BeamStatus } from '../lib/beam';
import { QUICK_EVENT, takeQuickSend } from '../lib/quicksend';
import { canSystemShare, shareLabel, systemShare } from '../lib/share';
import { PlatformIcon } from './DevicesPanel';

type Phase = 'compose' | 'uploading' | 'sending' | Outgoing['state'];

interface Job {
  to: Device;
  phase: Phase;
  progress: number; // 0..1 of the current phase
  outId?: string;
  error?: string;
  summary: string;
  beamId: string;
}

const beamStatus: Record<Phase, BeamStatus> = {
  compose: 'connecting',
  uploading: 'preparing',
  sending: 'connecting',
  waiting: 'waiting',
  accepted: 'transferring',
  saving: 'transferring',
  done: 'done',
  declined: 'declined',
  failed: 'failed',
  cancelled: 'cancelled',
};

/**
 * Pick files or write a note, choose a device, send. The other device gets an
 * Accept / Refuse prompt; this screen follows along until it's received.
 */
export function SendPanel({ me, active, devicesVersion }: { me: Me | null; active: boolean; devicesVersion: number }) {
  const owner = !!me?.owner;
  const [files, setFiles] = useState<PickedFile[]>([]);
  const [text, setText] = useState('');
  const [over, setOver] = useState(false);
  const [devices, setDevices] = useState<Device[] | null>(null);
  const [looking, setLooking] = useState(false);
  const [target, setTarget] = useState<string | null>(null);
  const [job, setJob] = useState<Job | null>(null);
  const fileInput = useRef<HTMLInputElement>(null);
  const folderInput = useRef<HTMLInputElement>(null);
  const abortRef = useRef<AbortController | null>(null);
  const canFolder = supportsFolderPick() && !isAndroidApp();
  const [codeView, setCodeView] = useState<{ code: string; owner: string; expiresAt: string } | null>(null);
  const [making, setMaking] = useState<number | null>(null);
  const [hotspot, setHotspot] = useState(false);
  const canHotspot = isAndroidApp() && !!(window as any).FerryAndroid?.hotspotSupported?.();
  const known = useRef<Set<string> | null>(null);

  // While the hotspot sheet is open, the first new browser that connects is the other phone.
  useEffect(() => {
    if (!devices) return;
    if (!hotspot) {
      known.current = null;
      return;
    }
    if (known.current === null) {
      known.current = new Set(devices.map((d) => d.id));
      return;
    }
    const fresh = devices.find((d) => !known.current!.has(d.id));
    if (fresh) {
      setTarget(fresh.id);
      setHotspot(false);
      toast(`${fresh.name} connected`);
    }
  }, [devices, hotspot]);

  async function makeCode() {
    if (!hasContent) return;
    setMaking(0);
    try {
      const share = await api.create({
        text,
        expiresMinutes: 60,
        sender: me?.name || '',
        files: files.map((f) => ({ name: f.path, size: f.file.size, storedSize: f.file.size, type: f.file.type })),
      });
      if (files.length) {
        await uploadAll(share, share.owner!, files, null, (p: Progress) => setMaking(p.sent / Math.max(p.total, 1)), new AbortController().signal);
      }
      setCodeView({ code: share.code, owner: share.owner!, expiresAt: share.expiresAt });
    } catch (e: any) {
      toast(`Couldn't create a code: ${e.message}`);
    } finally {
      setMaking(null);
    }
  }

  const addFiles = useCallback((list: PickedFile[]) => {
    if (!list.length) return;
    setFiles((prev) => {
      const seen = new Set(prev.map((p) => p.path + p.file.size));
      return [...prev, ...list.filter((p) => !seen.has(p.path + p.file.size))];
    });
  }, []);

  // Devices on the network.
  const load = useCallback(async (refresh?: '1' | 'scan') => {
    if (refresh) setLooking(true);
    try {
      const d = await api.devices(refresh);
      const list = [...d.paired.filter((p) => p.online), ...d.nearby];
      setDevices(list);
      setTarget((t) => (t && list.some((x) => x.id === t) ? t : list.length === 1 ? list[0].id : t));
    } catch {
      /* offline */
    } finally {
      setLooking(false);
    }
  }, []);
  useEffect(() => {
    load('1');
    const t = setInterval(() => load(), 4000);
    return () => clearInterval(t);
  }, [load, devicesVersion]);

  // Paste files or text anywhere.
  useEffect(() => {
    if (!active || job) return;
    const onPaste = (e: ClipboardEvent) => {
      const dt = e.clipboardData;
      if (!dt) return;
      const pasted = Array.from(dt.files);
      if (pasted.length) {
        e.preventDefault();
        addFiles(pasted.map((f) => ({ file: f, path: f.name })));
        return;
      }
      if ((e.target as HTMLElement)?.closest('input, textarea')) return;
      const t = dt.getData('text');
      if (t) {
        e.preventDefault();
        setText((cur) => (cur ? cur + '\n' : '') + t);
      }
    };
    document.addEventListener('paste', onPaste);
    return () => document.removeEventListener('paste', onPaste);
  }, [active, job, addFiles]);

  // Files shared to the Android app from other apps.
  useEffect(() => {
    if (!isAndroidApp()) return;
    let reading = false;
    const pull = async () => {
      if (reading) return;
      reading = true;
      try {
        const got = await takeAndroidShared();
        if (!got) return;
        setJob(null);
        if (got.files.length) addFiles(got.files.map((f) => ({ file: f, path: f.name })));
        if (got.text) setText(got.text);
        if (got.failed.length) {
          toast(
            got.failed.length === 1
              ? `Couldn't read ${got.failed[0]}. Share it to Ferry again.`
              : `Couldn't read ${got.failed.length} files. Share them to Ferry again.`,
          );
        }
        window.dispatchEvent(new Event('ferry-show-send'));
      } finally {
        reading = false;
      }
    };
    pull();
    window.addEventListener('ferry-shared', pull);
    return () => window.removeEventListener('ferry-shared', pull);
  }, [addFiles]);

  // Follow the request until it's answered.
  useEffect(() => {
    if (!job?.outId || ['done', 'declined', 'failed', 'cancelled'].includes(job.phase)) return;
    const t = setInterval(async () => {
      try {
        const list = owner ? (await api.outbox()).outgoing : (await guestApi.poll()).outgoing;
        const o = list.find((x) => x.id === job.outId);
        if (!o) return;
        setJob((j) => (j ? { ...j, phase: o.state, progress: o.progress, error: o.error } : j));
      } catch {
        /* keep polling */
      }
    }, 900);
    return () => clearInterval(t);
  }, [job, owner]);

  // Drive the connect animation from the job's progress.
  useEffect(() => {
    if (!job) return;
    beam({
      id: job.beamId,
      dir: 'out',
      name: job.to.name,
      platform: job.to.platform,
      status: beamStatus[job.phase] || 'connecting',
      progress: job.progress,
      detail: job.phase === 'failed' ? job.error : job.phase === 'done' ? `Got ${job.summary}` : undefined,
    });
  }, [job]);

  const totalSize = files.reduce((n, f) => n + f.file.size, 0);
  const hasContent = files.length > 0 || text.trim().length > 0;
  const chosen = devices?.find((d) => d.id === target) || null;

  async function send(over?: { to: Device; files: PickedFile[]; text: string; tap?: string; beamId?: string }) {
    const to = over?.to ?? chosen;
    const fs = over?.files ?? files;
    const tx = over?.text ?? text;
    if (!to || (!fs.length && !tx.trim())) return;
    const summary =
      fs.length === 0 ? 'Text' : fs.length === 1 ? fs[0].path.split('/').pop()! : `${fs.length} files`;
    const beamId = over?.beamId ?? Math.random().toString(36).slice(2);
    setJob({ to: to, phase: fs.length ? 'uploading' : 'sending', progress: 0, summary, beamId });
    try {
      const share = await api.create({
        text: tx,
        expiresMinutes: 60,
        sender: me?.name || '',
        files: fs.map((f) => ({ name: f.path, size: f.file.size, storedSize: f.file.size, type: f.file.type })),
      });
      if (fs.length) {
        const ac = new AbortController();
        abortRef.current = ac;
        await uploadAll(share, share.owner!, fs, null, (p: Progress) => {
          setJob((j) => (j ? { ...j, progress: p.sent / Math.max(p.total, 1) } : j));
        }, ac.signal);
      }
      setJob((j) => (j ? { ...j, phase: 'sending', progress: 0 } : j));
      const out =
        to.id === 'host'
          ? await guestApi.send(share.code, share.owner!)
          : await api.send(share.code, share.owner!, to.id, over?.tap);
      setJob((j) => (j ? { ...j, phase: (out.state as Phase) || 'waiting', outId: out.id } : j));
    } catch (e: any) {
      if (e.message === 'Cancelled') {
        beam({ id: beamId, dir: 'out', name: to.name, status: 'cancelled' });
        setJob(null);
        return;
      }
      setJob((j) => (j ? { ...j, phase: 'failed', error: e.message } : j));
    }
  }

  // Hand the files to the system share sheet: AirDrop on Apple devices, Quick Share on Android.
  const [sharing, setSharing] = useState<number | null>(null);
  async function shareNow(fs: PickedFile[] = files, tx: string = text) {
    if (sharing !== null) return;
    setSharing(0);
    try {
      await systemShare(
        fs.map((f) => f.file),
        tx,
        (p) => setSharing(p),
      );
    } catch (e: any) {
      if (e.needsTap) {
        addFiles(fs);
        if (tx) setText(tx);
        toast(`Tap "${shareLabel()}" to open the share menu`);
      } else toast(e.message);
    } finally {
      setSharing(null);
    }
  }

  // Sends started by dropping on the island at the top.
  const sendRef = useRef(send);
  const shareRef = useRef(shareNow);
  const jobRef = useRef(job);
  sendRef.current = send;
  shareRef.current = shareNow;
  jobRef.current = job;
  useEffect(() => {
    const run = async () => {
      const q = takeQuickSend();
      if (!q) return;
      const busy = jobRef.current && !['done', 'declined', 'failed', 'cancelled'].includes(jobRef.current.phase);
      if (q.share) {
        shareRef.current(q.files, q.text);
        return;
      }
      if (!q.deviceId || busy) {
        if (busy) toast('Added to Send. It goes out after the current transfer.');
        if (!busy) setJob(null);
        addFiles(q.files);
        if (q.text) setText((cur) => (cur ? cur + '\n' : '') + q.text);
        return;
      }
      let to: Device | undefined;
      try {
        const d = await api.devices();
        to = [...d.paired, ...d.nearby].find((x) => x.id === q.deviceId);
      } catch {
        /* offline */
      }
      if (!to) {
        toast("That device isn't around anymore");
        addFiles(q.files);
        return;
      }
      setFiles(q.files);
      setText(q.text);
      setTarget(to.id);
      sendRef.current({ to, files: q.files, text: q.text });
    };
    run();
    window.addEventListener(QUICK_EVENT, run);
    return () => window.removeEventListener(QUICK_EVENT, run);
  }, [addFiles]);

  // Touch to send (Android, NFC): while something is picked, touching another phone that
  // runs Ferry sends it there, and that phone takes it without asking.
  const bridge = (window as any).FerryAndroid;
  const canTap = owner && !!bridge?.tapSupported?.();
  const [nfcOn, setNfcOn] = useState(() => !!bridge?.tapEnabled?.());
  const busyNow = !!job && !['done', 'declined', 'failed', 'cancelled'].includes(job.phase);
  const tapReady = canTap && active && hasContent && !busyNow && !codeView;
  useEffect(() => {
    if (!canTap) return;
    bridge.setTapReady(tapReady);
    return () => bridge.setTapReady(false);
  }, [canTap, tapReady, bridge]);
  useEffect(() => {
    if (!canTap) return;
    const check = () => setNfcOn(!!bridge.tapEnabled());
    window.addEventListener('focus', check);
    document.addEventListener('visibilitychange', check);
    return () => {
      window.removeEventListener('focus', check);
      document.removeEventListener('visibilitychange', check);
    };
  }, [canTap, bridge]);
  const filesRef = useRef(files);
  const textRef = useRef(text);
  filesRef.current = files;
  textRef.current = text;
  useEffect(() => {
    if (!canTap) return;
    const onTap = async (e: Event) => {
      const info = (e as CustomEvent<TapInfo>).detail;
      if (!info?.id || jobRef.current && !['done', 'declined', 'failed', 'cancelled'].includes(jobRef.current.phase)) return;
      const fs = filesRef.current;
      const tx = textRef.current;
      if (!fs.length && !tx.trim()) return;
      const hold = Math.random().toString(36).slice(2);
      beam({ id: hold, dir: 'out', name: info.name || 'Phone', platform: info.platform, status: 'connecting' });
      try {
        const peer = await api.tapPeer(info);
        const to: Device = { ...peer, online: true, paired: false };
        setTarget(to.id);
        sendRef.current({ to, files: fs, text: tx, tap: info.tap, beamId: hold });
      } catch (err: any) {
        beam({ id: hold, dir: 'out', name: info.name || 'Phone', platform: info.platform, status: 'failed', detail: err.message });
      }
    };
    const onErr = (e: Event) => toast(String((e as CustomEvent).detail || "Couldn't read the other phone"));
    window.addEventListener('ferry-tap', onTap);
    window.addEventListener('ferry-tap-error', onErr);
    return () => {
      window.removeEventListener('ferry-tap', onTap);
      window.removeEventListener('ferry-tap-error', onErr);
    };
  }, [canTap]);

  async function cancel() {
    abortRef.current?.abort();
    if (job?.outId) {
      await (owner ? api.cancelSend(job.outId) : guestApi.cancel(job.outId)).catch(() => {});
    }
    setJob((j) => (j ? { ...j, phase: 'cancelled' } : j));
  }

  function reset(keep = false) {
    setJob(null);
    if (!keep) {
      setFiles([]);
      setText('');
    }
  }

  if (codeView) {
    return (
      <section className="panel stack" aria-labelledby="send-h">
        <div className="delivery">
          <h2 id="send-h">Your code</h2>
          <div className="pin-ticket" aria-label={`Code ${codeView.code.split('').join(' ')}`}>
            <b>
              {codeView.code.slice(0, 3)} {codeView.code.slice(3)}
            </b>
          </div>
          <p className="muted" style={{ margin: 0, maxWidth: 420 }}>
            On the other device, open Receive and type this code. It works for an hour on any device on this Wi-Fi.
          </p>
        </div>
        <div className="row">
          <button
            className="btn"
            style={{ flex: 1 }}
            onClick={async () => {
              await api.remove(codeView.code, codeView.owner).catch(() => {});
              setCodeView(null);
              toast('Code deleted');
            }}
          >
            <Trash2 size={18} aria-hidden /> Delete
          </button>
          <button
            className="btn primary"
            style={{ flex: 2 }}
            onClick={() => {
              setCodeView(null);
              reset();
            }}
          >
            Done
          </button>
        </div>
      </section>
    );
  }

  if (job) {
    const finished = ['done', 'declined', 'failed', 'cancelled'].includes(job.phase);
    const line =
      job.phase === 'uploading'
        ? `Preparing ${job.summary}…`
        : job.phase === 'sending'
          ? `Contacting ${job.to.name}…`
          : job.phase === 'waiting'
            ? `Waiting for ${job.to.name} to accept`
            : job.phase === 'accepted' || job.phase === 'saving'
              ? `${job.to.name} is receiving`
              : job.phase === 'done'
                ? `${job.to.name} received it`
                : job.phase === 'declined'
                  ? `${job.to.name} refused`
                  : job.phase === 'cancelled'
                    ? 'Cancelled'
                    : job.error || `Couldn't send to ${job.to.name}`;
    const showBar = job.phase === 'uploading' || job.phase === 'saving' || (job.phase === 'accepted' && job.progress > 0);
    return (
      <section className="panel stack" aria-labelledby="send-h">
        <div className={`delivery ${job.phase === 'done' ? 'ok' : job.phase === 'declined' || job.phase === 'failed' ? 'bad' : ''}`}>
          <span className="delivery-icon">
            {job.phase === 'done' ? <Check size={30} aria-hidden /> : <PlatformIcon platform={job.to.platform} size={30} />}
          </span>
          <h2 id="send-h">{line}</h2>
          <p className="muted" style={{ margin: 0 }}>
            {job.summary}
            {files.length ? `, ${formatBytes(totalSize)}` : ''}
          </p>
          {showBar ? (
            <div style={{ width: '100%', maxWidth: 360 }}>
              <Bar value={job.progress} />
            </div>
          ) : null}
          {job.phase === 'waiting' ? <span className="pulse" aria-hidden /> : null}
        </div>
        {finished ? (
          <div className="row">
            {job.phase !== 'done' ? (
              <button className="btn" style={{ flex: 1 }} onClick={() => reset(true)}>
                Back
              </button>
            ) : null}
            <button className="btn primary" style={{ flex: 2 }} onClick={() => reset()}>
              <Plus size={20} aria-hidden /> Send something else
            </button>
          </div>
        ) : (
          <button className="btn" onClick={cancel}>
            Cancel
          </button>
        )}
      </section>
    );
  }

  return (
    <section className="panel stack" aria-labelledby="send-h">
      <h2 id="send-h">Send</h2>

      <div
        className="drop"
        data-over={over}
        onDragOver={(e) => {
          e.preventDefault();
          setOver(true);
        }}
        onDragLeave={() => setOver(false)}
        onDrop={async (e) => {
          e.preventDefault();
          setOver(false);
          addFiles(await filesFromDrop(e.dataTransfer));
        }}
      >
        <div className="drop-icon" aria-hidden>
          <ArrowUpFromLine size={24} />
        </div>
        <span className="drop-title">{files.length ? 'Add more' : 'Choose files'}</span>
        <span className="muted small desktop-only">or drag them here</span>
        <div className="drop-actions">
          <button className="btn" onClick={() => fileInput.current?.click()}>
            <Plus size={18} aria-hidden /> Files
          </button>
          {canFolder ? (
            <button className="btn" onClick={() => folderInput.current?.click()}>
              <FolderUp size={18} aria-hidden /> Folder
            </button>
          ) : null}
        </div>
        <input
          ref={fileInput}
          type="file"
          multiple
          hidden
          onChange={(e) => {
            addFiles(Array.from(e.target.files || []).map((f) => ({ file: f, path: f.name })));
            e.target.value = '';
          }}
        />
        <input
          ref={folderInput}
          type="file"
          hidden
          {...({ webkitdirectory: '', directory: '' } as any)}
          onChange={(e) => {
            addFiles(Array.from(e.target.files || []).map((f) => ({ file: f, path: (f as any).webkitRelativePath || f.name })));
            e.target.value = '';
          }}
        />
      </div>

      {files.length ? (
        <div className="stack" style={{ gap: 8 }}>
          <div className="files-summary">
            <span>
              {files.length} {files.length === 1 ? 'file' : 'files'}, {formatBytes(totalSize)}
            </span>
            <button className="btn ghost small" style={{ minHeight: 32 }} onClick={() => setFiles([])}>
              Clear all
            </button>
          </div>
          <ul className="files" style={{ maxHeight: 240, overflow: 'auto' }}>
            {files.slice(0, 200).map((f, i) => (
              <li key={f.path + i}>
                <span className="ficon">
                  <KindIcon name={f.path} type={f.file.type} />
                </span>
                <span className="fname">
                  <b>{f.path.split('/').pop()}</b>
                  <small>
                    {formatBytes(f.file.size)}
                    {f.path.includes('/') ? ` in ${f.path.split('/').slice(0, -1).join('/')}` : ''}
                  </small>
                </span>
                <button
                  className="btn ghost icon"
                  aria-label={`Remove ${f.path}`}
                  onClick={() => setFiles((prev) => prev.filter((_, j) => j !== i))}
                >
                  <X size={18} aria-hidden />
                </button>
              </li>
            ))}
          </ul>
        </div>
      ) : null}

      {canTap && hasContent ? (
        nfcOn ? (
          <div className="tap-hint" role="status">
            <span className="tap-phones" aria-hidden>
              <i />
              <i />
            </span>
            <span>
              <b>Or touch phones to send</b>
              <small>Hold the back of this phone to another phone with Ferry. It saves it right away.</small>
            </span>
          </div>
        ) : (
          <button className="tap-hint off" onClick={() => bridge.openNfcSettings()}>
            <Nfc size={20} aria-hidden />
            <span>
              <b>Turn on NFC to send by touching phones</b>
              <small>Opens settings</small>
            </span>
          </button>
        )
      ) : null}

      <div className="field">
        <label htmlFor="send-text">{files.length ? 'Note (optional)' : 'Or send text'}</label>
        <textarea
          id="send-text"
          className="textarea"
          placeholder={files.length ? 'Add a note for the receiver' : 'A link, a note, a Wi-Fi password…'}
          value={text}
          onChange={(e) => setText(e.target.value)}
          rows={2}
        />
      </div>

      <div className="stack" style={{ gap: 8 }}>
        <div className="row" style={{ justifyContent: 'space-between' }}>
          <span className="label" id="to-l">
            Send to
          </span>
          {owner ? (
            <button className="btn ghost" style={{ minHeight: 34 }} disabled={looking} onClick={() => load('scan')}>
              <RefreshCw size={15} aria-hidden /> {looking ? 'Looking…' : 'Refresh'}
            </button>
          ) : null}
        </div>
        {devices === null ? (
          <p className="muted small">Looking for devices…</p>
        ) : devices.length === 0 ? (
          <div className="empty-devices">
            <b>No devices found</b>
            <span className="small muted">
              Open Ferry on the other device, on the same Wi-Fi. A phone or computer without Ferry can open this
              device's address in a browser and will show up here too.
            </span>
          </div>
        ) : (
          <div className="device-pick" role="radiogroup" aria-labelledby="to-l">
            {devices.map((d) => (
              <button
                key={d.id}
                role="radio"
                aria-checked={target === d.id}
                className="device-option"
                onClick={() => setTarget(d.id)}
              >
                <span className="dev-icon">
                  {d.platform === 'browser' ? <Globe size={20} aria-hidden /> : <PlatformIcon platform={d.platform} />}
                </span>
                <span className="device-option-text">
                  <b className="ellipsis">{d.name}</b>
                  <small>
                    {d.id === 'host' ? 'Connected' : d.platform === 'browser' ? 'Browser' : d.paired ? 'Paired' : 'Nearby'}
                    {d.autoAccept ? ', receives without asking' : ''}
                  </small>
                </span>
                <i className="radio" aria-hidden />
              </button>
            ))}
          </div>
        )}
      </div>

      <button className="btn primary block" disabled={!hasContent || !chosen} onClick={() => send()}>
        <Send size={20} aria-hidden />
        {!hasContent ? 'Choose files or write something' : !chosen ? 'Choose a device' : `Send to ${chosen.name}`}
      </button>

      {owner && bridge?.setBubbleEnabled && !bridge.bubbleEnabled() && !hasContent ? (
        <button className="tap-hint off" onClick={() => bridge.setBubbleEnabled(true)}>
          <Share size={20} aria-hidden />
          <span>
            <b>Send from Gallery without opening Ferry</b>
            <small>Turn on the Ferry bubble. It shows at the top of other apps.</small>
          </span>
        </button>
      ) : null}

      <div className="alt-actions">
        <button className="btn ghost" disabled={!hasContent || making !== null} onClick={makeCode}>
          <Hash size={17} aria-hidden />
          {making !== null ? `Preparing ${Math.round(making * 100)}%` : 'Get a code instead'}
        </button>
        {canSystemShare() ? (
          <button className="btn ghost" disabled={!hasContent || sharing !== null} onClick={() => shareNow()}>
            <Share size={17} aria-hidden />
            {sharing !== null ? `Preparing ${Math.round(sharing * 100)}%` : shareLabel()}
          </button>
        ) : null}
        {canHotspot ? (
          <button className="btn ghost" onClick={() => setHotspot(true)}>
            <WifiOff size={17} aria-hidden /> No Wi-Fi? Send over a hotspot
          </button>
        ) : null}
      </div>
      {hotspot ? <HotspotSendSheet name={me?.name || 'Ferry'} onClose={() => setHotspot(false)} /> : null}
    </section>
  );
}

interface HotspotState {
  state: 'off' | 'starting' | 'on' | 'error';
  ssid?: string;
  password?: string;
  ip?: string;
  port?: number;
  message?: string;
}

/** Starts this phone's own Wi-Fi and shows a code the other phone scans to join it. */
function HotspotSendSheet({ name, onClose }: { name: string; onClose: () => void }) {
  const bridge = (window as any).FerryAndroid;
  const [hs, setHs] = useState<HotspotState>({ state: 'starting' });
  useEffect(() => {
    const on = (e: Event) => setHs((e as CustomEvent).detail as HotspotState);
    window.addEventListener('ferry-hotspot', on);
    try {
      const cur = JSON.parse(bridge.hotspotState());
      if (cur.state === 'on' && cur.ip) setHs(cur);
      else bridge.startHotspot();
    } catch {
      bridge.startHotspot();
    }
    return () => window.removeEventListener('ferry-hotspot', on);
  }, [bridge]);

  const q = (v: string) => encodeURIComponent(v);
  const code =
    hs.state === 'on' && hs.ssid && hs.ip
      ? `ferry://join?s=${q(hs.ssid)}&p=${q(hs.password || '')}&h=${hs.ip}&port=${hs.port || 7070}&n=${q(name)}`
      : '';
  return (
    <Sheet title="Send over a hotspot" onClose={onClose}>
      <div className="stack">
        <div className="sheet-head">
          <div>
            <h2>Send over a hotspot</h2>
            <p className="muted" style={{ margin: '6px 0 0' }}>
              On the other phone, open Ferry, go to Receive and tap Scan the sender's code.
            </p>
          </div>
          <button className="btn ghost icon" aria-label="Close" onClick={onClose}>
            <X size={20} aria-hidden />
          </button>
        </div>
        {hs.state === 'error' ? (
          <div className="notice error">{hs.message}</div>
        ) : code ? (
          <>
            <QR className="big-qr" value={code} />
            <p className="muted small" style={{ margin: 0, textAlign: 'center' }}>
              Waiting for the other phone to connect…
            </p>
            <div className="addr">
              <span className="small">
                A computer can join too: Wi-Fi <b>{hs.ssid}</b>, password <b>{hs.password}</b>, then open Ferry or
                http://{hs.ip}:{hs.port || 7070}
              </span>
            </div>
          </>
        ) : (
          <p className="muted">Starting the hotspot…</p>
        )}
        <button
          className="btn"
          onClick={() => {
            bridge.stopHotspot();
            onClose();
          }}
        >
          Stop hotspot
        </button>
      </div>
    </Sheet>
  );
}
