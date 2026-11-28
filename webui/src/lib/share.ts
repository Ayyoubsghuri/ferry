import { isAndroidApp } from './util';

/**
 * Hands files to the system share sheet. In Safari on a Mac, iPhone or iPad that offers
 * AirDrop; on Android it offers Quick Share (which reaches AirDrop on phones that support
 * it) and every other app.
 */
const bridge = () => (window as any).FerryAndroid;

export function canSystemShare(): boolean {
  if (isAndroidApp()) return !!bridge()?.shareLaunch;
  try {
    return typeof navigator.share === 'function' && typeof navigator.canShare === 'function' &&
      navigator.canShare({ files: [new File(['x'], 'x.txt', { type: 'text/plain' })] });
  } catch {
    return false;
  }
}

const apple = /Mac|iPhone|iPad|iPod/.test(navigator.userAgent);

export function shareLabel(): string {
  if (isAndroidApp()) return 'Quick Share / AirDrop';
  return apple ? 'AirDrop or share' : 'Share with an app';
}

function toBase64(bytes: Uint8Array): string {
  let s = '';
  for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(s);
}

/** Throws with a readable message on failure; resolves false if the person closed the sheet. */
export async function systemShare(files: File[], text = '', onProgress?: (p: number) => void): Promise<boolean> {
  if (isAndroidApp()) {
    const b = bridge();
    b.shareReset();
    const total = files.reduce((n, f) => n + f.size, 0) || 1;
    let done = 0;
    for (const f of files) {
      if (!b.shareBegin(f.name)) throw new Error(`Couldn't prepare ${f.name}`);
      const PIECE = 2 * 1024 * 1024;
      for (let o = 0; o < f.size; o += PIECE) {
        const chunk = new Uint8Array(await f.slice(o, o + PIECE).arrayBuffer());
        if (!b.shareAppend(toBase64(chunk))) throw new Error(`Couldn't prepare ${f.name}`);
        done += chunk.length;
        onProgress?.(done / total);
      }
    }
    b.shareLaunch(text);
    return true;
  }
  try {
    await navigator.share({ files, ...(text ? { text } : {}) });
    return true;
  } catch (e: any) {
    if (e?.name === 'AbortError') return false;
    if (e?.name === 'NotAllowedError') throw Object.assign(new Error('needs-tap'), { needsTap: true });
    throw new Error(e?.message || "Couldn't open the share menu");
  }
}
