import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import './App.css';
import { BACKGROUND_SHRINK_URL, inAndroidApp } from './lib/androidApp';
import { setAppBusy } from './lib/appBusy';
import type { ConversionPhase, ConvertResult } from './lib/convert';
import { ConversionCancelledError, type ConversionHandle, prepareConverter, releaseOutputs, startConversion } from './lib/converter';
import { type AlertPermission, askForDoneAlerts, clearDoneAlert, doneAlertPermission, notifyDone } from './lib/doneNotification';
import { keepScreenOn } from './lib/keepScreenOn';
import { clearJob, forgetResult, fromSavedResult, loadJob, saveFile, saveState, type SavedSettings, toSavedResult } from './lib/savedJob';

const MB = 1024 * 1024;
const SIZE_PRESETS_MB = [10, 20, 50, 100];
const DEFAULT_TARGET_MB = 20;

type Status = 'idle' | 'converting' | 'done' | 'error';

// Errors are stored as translation keys (or a raw engine message) and only
// rendered through t(), so an error that is on screen when the user switches
// language re-renders in the new language.
type AppError = { key: string; params?: Record<string, unknown> } | { message: string };

function formatBytes(bytes: number): string {
  return `${(bytes / MB).toFixed(2)} MB`;
}

// Shares can arrive with an empty or generic type when the sending app
// doesn't report one, so fall back to the extension before rejecting.
const VIDEO_EXTENSIONS = /\.(mp4|m4v|mov|webm|mkv|avi|mpe?g|3gp|3g2|ts|mts|m2ts|wmv|flv|ogv)$/i;

// Too little of a pass has run before this for its pace to mean anything.
const MIN_PROGRESS_FOR_ESTIMATE = 0.03;

function looksLikeVideo(file: File): boolean {
  if (file.type.startsWith('video/')) return true;
  return (file.type === '' || file.type === 'application/octet-stream') && VIDEO_EXTENSIONS.test(file.name);
}

function App() {
  const { t } = useTranslation();
  const [file, setFile] = useState<File | null>(null);
  const [targetMb, setTargetMb] = useState(DEFAULT_TARGET_MB);
  const [hevcAvailable, setHevcAvailable] = useState(false);
  // H.265 is used automatically whenever the GPU can hardware-encode it. This
  // opt-in forces the universally-playable H.264 instead, for the cases the app
  // can't detect: some players and upload targets won't inline-preview HEVC.
  const [forceH264, setForceH264] = useState(false);
  const [stripMetadata, setStripMetadata] = useState(true);
  const [status, setStatus] = useState<Status>('idle');
  const [progress, setProgress] = useState(0);
  const [phase, setPhase] = useState<ConversionPhase>('encoding');
  const [paused, setPaused] = useState(false);
  // False while the ffmpeg.wasm engine runs: it can't stop mid-encode.
  const [pausable, setPausable] = useState(true);
  // Which encode of this conversion is running, from 1. Anything past the
  // first is a correction pass.
  const [attempt, setAttempt] = useState(1);
  // Seconds the running pass still needs, or null until that can be judged.
  const [secondsLeft, setSecondsLeft] = useState<number | null>(null);
  // Timing of the running pass, for the estimate above. Time spent paused is
  // kept out of it, and the last pass's length stands in at the start of the
  // next one, which re-encodes the same video.
  const passTiming = useRef({ attempt: 0, startedAt: 0, pausedMs: 0, pausedAt: null as number | null, lastPassMs: null as number | null });
  // Set when the result can't be played here, which hides the preview.
  const [previewFailed, setPreviewFailed] = useState(false);
  const conversionRef = useRef<ConversionHandle | null>(null);
  const [result, setResult] = useState<ConvertResult | null>(null);
  const [resultUrl, setResultUrl] = useState<string | null>(null);
  const [error, setError] = useState<AppError | null>(null);
  // Set when the page came back from being thrown away mid-conversion.
  const [notice, setNotice] = useState<string | null>(null);
  // Set to restart a conversion the page lost, once the restored file and
  // settings have rendered; holds how many restarts in a row this makes.
  const autoRestart = useRef<number | null>(null);
  // How many restarts in a row the next conversion is; zero unless it is one.
  const restartCount = useRef(0);
  // Set once the user picks a video, which then wins over anything restored.
  const fileChosen = useRef(false);
  // True until the saved job has been looked for, so an update can't reload
  // the page in the moment before a restored video lands.
  const [restoring, setRestoring] = useState(true);
  // Whether a "video is ready" alert can be shown, asked for from a button
  // while a shrink runs rather than on launch.
  const [alertPermission, setAlertPermission] = useState<AlertPermission>(doneAlertPermission);
  // Inside the Android app, which can shrink in the background itself.
  const [androidApp] = useState(inAndroidApp);
  const [isDragging, setIsDragging] = useState(false);
  const [receivingShare, setReceivingShare] = useState(false);
  const fileInputRef = useRef<HTMLInputElement>(null);
  // Last percent actually pushed into state, so identical values don't render.
  const lastPercent = useRef(-1);
  const shareTargetPending = useRef(location.search.includes('share-target'));
  // Kept apart from the above, which the share handoff clears before the
  // restore below gets to look.
  const launchedByShare = useRef(location.search.includes('share-target'));
  // Set when the user cancels the share handoff: the worker may still deliver
  // the file (or an error) afterwards, and both should be dropped silently.
  // Never reset — a new share launch is a fresh navigation.
  const shareCancelled = useRef(false);
  const cancelShareRef = useRef<() => void>(() => {});

  useEffect(() => {
    // Imported rather than called directly so the probe's own mediabunny
    // dependency stays out of the startup bundle along with the engine.
    import('./lib/capabilities')
      .then(({ detectHevcHardwareSupport }) => detectHevcHardwareSupport())
      .then((supported) => setHevcAvailable(supported))
      .catch(() => setHevcAvailable(false));
  }, []);

  // Results kept on disk by an earlier visit were either downloaded or
  // abandoned; a page reload brings a result back from the saved job instead.
  useEffect(() => {
    releaseOutputs();
  }, []);

  useEffect(() => {
    return () => {
      if (resultUrl) URL.revokeObjectURL(resultUrl);
    };
  }, [resultUrl]);

  // A loaded file covers every state a reload would destroy: the selection
  // itself, a conversion in flight, and a result not yet downloaded (reset()
  // clears the file along with the rest). A share handoff in flight counts
  // too — the file only exists in the old worker's memory, so an auto-update
  // reload here would drop it on the floor with no error. So does an error on
  // screen: returning to the app checks for updates, so a share that failed
  // was often followed at once by an update that reloaded the page and wiped
  // the error, leaving an empty app with no hint of what went wrong.
  useEffect(() => {
    setAppBusy(file !== null || receivingShare || restoring || error !== null);
  }, [file, receivingShare, restoring, error]);

  const reset = useCallback(() => {
    setFile(null);
    setNotice(null);
    setStatus('idle');
    setProgress(0);
    lastPercent.current = -1;
    setPhase('encoding');
    setPaused(false);
    setAttempt(1);
    setSecondsLeft(null);
    setPreviewFailed(false);
    setResult(null);
    setError(null);
    setResultUrl((prev) => {
      if (prev) URL.revokeObjectURL(prev);
      return null;
    });
    void clearJob();
    releaseOutputs();
  }, []);

  const handleFile = useCallback(
    (chosen: File | null) => {
      if (!chosen) return;
      if (!looksLikeVideo(chosen)) {
        setError({ key: 'errors.notVideo' });
        return;
      }
      reset();
      fileChosen.current = true;
      setFile(chosen);
      void saveFile(chosen);
      // mediabunny is the bulk of this app's JavaScript and nothing converts
      // until a file is picked, so the engine is fetched here rather than at
      // startup. Nothing waits on this; it just means the engine is usually
      // already there by the time Convert is pressed. Every built chunk is
      // precached, so this costs nothing offline.
      prepareConverter();
    },
    [reset],
  );

  useEffect(() => {
    const sw = navigator.serviceWorker;
    if (!sw) return;
    // Two separate deadlines: the handshake with the worker should be nearly
    // instant, but streaming the body can legitimately take minutes when the
    // sharing app has to pull the video down from the cloud first.
    let handshakeTimer: number | undefined;
    let transferTimer: number | undefined;
    const clearTimers = () => {
      clearTimeout(handshakeTimer);
      clearTimeout(transferTimer);
    };
    cancelShareRef.current = () => {
      shareCancelled.current = true;
      clearTimers();
      setReceivingShare(false);
    };
    const onMessage = (event: MessageEvent) => {
      if (shareCancelled.current) return;
      if (event.data?.type === 'SHARE_TARGET_RECEIVING') {
        clearTimeout(handshakeTimer);
        transferTimer = window.setTimeout(() => {
          setReceivingShare(false);
          setError({ key: 'errors.shareTimeout' });
        }, 300_000);
      } else if (event.data?.type === 'SHARE_TARGET_FILE' && event.data.file instanceof File) {
        clearTimers();
        setReceivingShare(false);
        // handleFile() calls reset(), so a file that arrives after an error
        // above still loads and clears the error.
        handleFile(event.data.file);
      } else if (event.data?.type === 'SHARE_TARGET_ERROR') {
        clearTimers();
        setReceivingShare(false);
        setError({ key: 'errors.shareFailed', params: { message: event.data.message } });
      }
    };
    sw.addEventListener('message', onMessage);
    sw.startMessages();
    // The service worker holds the shared file until the page confirms it is
    // listening, so tell it once per share-target launch. The ref (rather
    // than checking location.search here) keeps a StrictMode remount from
    // seeing the already-cleaned URL and skipping the listener setup.
    if (shareTargetPending.current) {
      shareTargetPending.current = false;
      history.replaceState(null, '', location.pathname);
      setReceivingShare(true);
      // controller can be null right after the worker activates (or after a
      // hard reload); the worker only needs the message to come from this
      // page, so fall back to the active registration instead of waiting
      // out the handshake timer.
      if (sw.controller) {
        sw.controller.postMessage('share-ready');
      } else {
        void sw.ready.then((registration) => registration.active?.postMessage('share-ready'));
      }
      handshakeTimer = window.setTimeout(() => {
        setReceivingShare(false);
        setError({ key: 'errors.shareNeverArrived' });
      }, 10_000);
    }
    return () => {
      clearTimers();
      sw.removeEventListener('message', onMessage);
    };
  }, [handleFile]);

  const handleConvert = useCallback(async () => {
    if (!file) return;
    const restarts = restartCount.current;
    restartCount.current = 0;
    const settings: SavedSettings = { targetMb, forceH264, stripMetadata };
    void saveState({ settings, converting: true, restarts, result: null });
    setStatus('converting');
    setProgress(0);
    lastPercent.current = -1;
    setPhase('encoding');
    setPaused(false);
    setPausable(true);
    setAttempt(1);
    setSecondsLeft(null);
    setPreviewFailed(false);
    passTiming.current = { attempt: 0, startedAt: 0, pausedMs: 0, pausedAt: null, lastPassMs: null };
    setError(null);
    // H.265 whenever the GPU supports it, unless the user forces H.264.
    const preferHevc = hevcAvailable && !forceH264;
    try {
      const conversion = await startConversion({
        file,
        targetSizeBytes: targetMb * MB,
        preferHevc,
        stripMetadata,
        onProgress: (p, currentPhase, canPause, currentAttempt) => {
          const timing = passTiming.current;
          const now = performance.now();
          if (currentAttempt !== timing.attempt) {
            const lastPassMs = timing.attempt > 0 ? now - timing.startedAt - timing.pausedMs : null;
            passTiming.current = { attempt: currentAttempt, startedAt: now, pausedMs: 0, pausedAt: null, lastPassMs };
            setAttempt(currentAttempt);
            setSecondsLeft(lastPassMs === null ? null : lastPassMs / 1000);
          } else if (Math.round(p * 100) < lastPercent.current) {
            // The same attempt started over (an interrupted encode running
            // again, or the fallback engine taking it on): time it from here.
            passTiming.current = { ...timing, startedAt: now, pausedMs: 0, pausedAt: timing.pausedAt === null ? null : now };
            setSecondsLeft(null);
          }
          // The bar only ever renders whole percent, so every sub-percent tick
          // re-rendered the whole tree for no visible change — on the main
          // thread, while the encoder is running and contending for it.
          const percent = Math.round(p * 100);
          if (percent !== lastPercent.current) {
            lastPercent.current = percent;
            setProgress(p);
            const { startedAt, pausedMs, lastPassMs } = passTiming.current;
            const elapsedMs = now - startedAt - pausedMs;
            if (p >= MIN_PROGRESS_FOR_ESTIMATE && p < 1) setSecondsLeft((elapsedMs * (1 - p)) / p / 1000);
            else if (lastPassMs !== null) setSecondsLeft((lastPassMs * (1 - p)) / 1000);
          }
          setPhase(currentPhase);
          setPausable(canPause);
        },
      });
      conversionRef.current = conversion;
      const converted = await conversion.result;
      setResult(converted);
      setResultUrl(URL.createObjectURL(converted.blob));
      setStatus('done');
      setNotice(null);
      // A nudge for someone who put the phone down to wait.
      navigator.vibrate?.(200);
      // And an alert for someone who switched to another app meanwhile.
      void notifyDone(t('notify.title'), `${formatBytes(file.size)} → ${formatBytes(converted.blob.size)}`);
      void saveState({ settings, converting: false, restarts: 0, result: toSavedResult(converted, file) });
    } catch (e) {
      if (e instanceof ConversionCancelledError) {
        // Back to the chosen video and its settings, ready to go again. Saved
        // as not converting, so a reload doesn't start it over by itself.
        setStatus('idle');
        setProgress(0);
        lastPercent.current = -1;
        setNotice(null);
        void saveState({ settings, converting: false, restarts: 0, result: null });
        // Cancelling stopped the worker; have the next one ready.
        prepareConverter();
        return;
      }
      setError(e instanceof Error ? { message: e.message } : { key: 'errors.conversionFailed' });
      setStatus('error');
      void saveState({ settings, converting: false, restarts: 0, result: null });
    } finally {
      conversionRef.current = null;
      setPaused(false);
    }
  }, [file, targetMb, hevcAvailable, forceH264, stripMetadata, t]);

  // Brings back whatever the last page was holding when the browser threw it
  // away in the background: the video and settings, a result not yet
  // downloaded, or a conversion that was running, which starts over by
  // itself. Only once in a row, though: if the conversion itself is what gets
  // the page killed (running out of memory, say), restarting it on every
  // reload would never end.
  const restoreChecked = useRef(false);
  useEffect(() => {
    if (restoreChecked.current) return;
    restoreChecked.current = true;
    // A video shared into the app replaces whatever was saved.
    if (launchedByShare.current) {
      setRestoring(false);
      void clearJob();
      return;
    }
    void loadJob().then((saved) => {
      setRestoring(false);
      // Nothing saved, or the user picked something while this was loading.
      if (!saved || fileChosen.current) return;
      setFile(saved.file);
      prepareConverter();
      const state = saved.state;
      if (!state) return;
      setTargetMb(state.settings.targetMb);
      setForceH264(state.settings.forceH264);
      setStripMetadata(state.settings.stripMetadata);
      if (state.result) {
        const restored = fromSavedResult(state.result, saved.file);
        setResult(restored);
        setResultUrl(URL.createObjectURL(restored.blob));
        setStatus('done');
      } else if (state.converting) {
        if (state.restarts < 1) {
          setNotice('notice.restarted');
          autoRestart.current = state.restarts + 1;
        } else {
          setNotice('notice.interruptedAgain');
          void saveState({ ...state, converting: false });
        }
      }
    });
  }, []);

  useEffect(() => {
    if (autoRestart.current === null || !file) return;
    restartCount.current = autoRestart.current;
    autoRestart.current = null;
    void handleConvert();
  }, [file, handleConvert]);

  // Stops the screen timing out and locking partway through. Pressing the
  // power button still locks it; the steps above cover that.
  useEffect(() => {
    if (status !== 'converting' || paused) return;
    return keepScreenOn();
  }, [status, paused]);

  const togglePause = useCallback(() => {
    const conversion = conversionRef.current;
    if (!conversion) return;
    const timing = passTiming.current;
    if (paused) {
      conversion.resume();
      if (timing.pausedAt !== null) timing.pausedMs += performance.now() - timing.pausedAt;
      timing.pausedAt = null;
    } else {
      conversion.pause();
      timing.pausedAt = performance.now();
    }
    setPaused(!paused);
  }, [paused]);

  // Coming back to the app makes the alert redundant. The permission is
  // read again too, since it can be changed in the system settings meanwhile.
  useEffect(() => {
    const onVisible = () => {
      if (document.visibilityState !== 'visible') return;
      setAlertPermission(doneAlertPermission());
      void clearDoneAlert();
    };
    document.addEventListener('visibilitychange', onVisible);
    return () => document.removeEventListener('visibilitychange', onVisible);
  }, []);

  const offerDoneAlert = useCallback(() => {
    void askForDoneAlerts().then(setAlertPermission);
  }, []);

  const cancelConversion = useCallback(() => {
    conversionRef.current?.cancel();
  }, []);

  // Shows how far along it is in the tab or task switcher, for anyone who
  // looked away while it runs.
  useEffect(() => {
    if (status === 'converting') document.title = `${Math.round(progress * 100)}% · Video Shrinker`;
    else if (status === 'done') document.title = '✓ Video Shrinker';
    else document.title = 'Video Shrinker';
  }, [status, progress]);

  // None of the skip paths shrank anything, so "-shrunk" would be a lie. The
  // untouched file is the source object itself, and keeps its own name and
  // container; anything else that skipped encoding is a metadata-stripped copy.
  const skippedEncode = result ? result.engine === 'original' || result.engine === 'remux' || result.engine === 'unshrinkable' : false;
  const baseName = file?.name.replace(/\.[^.]+$/, '') ?? 'video';
  const downloadName = !file
    ? 'shrunk.mp4'
    : result?.blob === file
      ? file.name
      : skippedEncode
        ? `${baseName}-clean.mp4`
        : `${baseName}-shrunk.mp4`;
  const converting = status === 'converting';
  // No encoder holds to a hard limit, so the passes can run out with the
  // closest attempt still over what was asked for. That has to be said: the
  // usual reason for a target is an upload limit, which such a file fails.
  const overTarget = !!result && !skippedEncode && result.targetSizeBytes !== undefined && result.blob.size > result.targetSizeBytes;
  const percentSmaller = file && result && file.size > 0 ? Math.round((1 - result.blob.size / file.size) * 100) : 0;
  // The system share sheet, where there is one that takes video files: on a
  // phone the result is nearly always headed for another app, and this skips
  // saving it and finding it again from there.
  const shareFile = useMemo(() => {
    if (status !== 'done' || !result) return null;
    if (result.blob === file) return file;
    return new File([result.blob], downloadName, { type: result.blob.type || 'video/mp4' });
  }, [status, result, file, downloadName]);
  const canShare = useMemo(() => {
    if (!shareFile || typeof navigator.canShare !== 'function') return false;
    try {
      return navigator.canShare({ files: [shareFile] });
    } catch {
      return false;
    }
  }, [shareFile]);
  const shareResult = () => {
    if (!shareFile) return;
    setError(null);
    navigator.share({ files: [shareFile] }).catch((err: unknown) => {
      // Closing the share sheet without picking anything is not a failure.
      if (err instanceof DOMException && err.name === 'AbortError') return;
      setError({ key: 'errors.shareOutFailed' });
    });
  };
  const timeLeft =
    secondsLeft === null
      ? null
      : secondsLeft < 55
        ? t('convert.secondsLeft', { seconds: Math.max(5, Math.round(secondsLeft / 5) * 5) })
        : t('convert.minutesLeft', { minutes: Math.round(secondsLeft / 60) });
  const codecLabel = result?.codec === 'hevc' ? 'H.265' : 'H.264';
  const sizeLabel = result?.width && result.height ? ` · ${result.width}×${result.height}` : '';

  return (
    <div className="app">
      <header>
        <h1>Video Shrinker</h1>
        <p className="tagline">{t('tagline')}</p>
        <ul className="privacy-facts">
          <li>{t('privacy.local')}</li>
          <li>{t('privacy.clean')}</li>
          <li>{t('privacy.installable')}</li>
        </ul>
      </header>

      <main>
        {/* Locked while converting: a new video picked mid-conversion left the
            old one running unseen, and pressing Convert again ran both at once
            in the same worker, which mixed up their progress and results. The
            drop is still swallowed so the browser doesn't open the file itself. */}
        <div
          className={`dropzone${isDragging ? ' dragging' : ''}${file ? ' has-file' : ''}${converting ? ' locked' : ''}`}
          aria-disabled={converting}
          onDragOver={(e) => {
            e.preventDefault();
            if (!converting) setIsDragging(true);
          }}
          onDragLeave={() => setIsDragging(false)}
          onDrop={(e) => {
            e.preventDefault();
            setIsDragging(false);
            if (!converting) handleFile(e.dataTransfer.files[0] ?? null);
          }}
          onClick={() => {
            if (!converting) fileInputRef.current?.click();
          }}
        >
          <input
            ref={fileInputRef}
            type="file"
            accept="video/*"
            hidden
            onChange={(e) => handleFile(e.target.files?.[0] ?? null)}
          />
          {file ? (
            <div className="file-info">
              <strong>{file.name}</strong>
              <span>{formatBytes(file.size)}</span>
            </div>
          ) : (
            <div className="file-info">
              <strong>{t('dropzone.prompt')}</strong>
              <span>{t('dropzone.formats')}</span>
            </div>
          )}
        </div>

        {androidApp && !converting && (
          <a className="link-button background-shrink" href={BACKGROUND_SHRINK_URL}>
            {t('dropzone.background')}
          </a>
        )}

        <div className="controls">
          <label className="field">
            <span>{t('controls.targetSize')}</span>
            <div className="size-input-row">
              <div className="size-input">
                <input
                  type="number"
                  min={1}
                  value={targetMb}
                  onChange={(e) => setTargetMb(Math.max(1, Number(e.target.value) || 1))}
                />
                <span className="unit">MB</span>
              </div>
              <div className="stepper">
                <button
                  type="button"
                  className="step-button"
                  aria-label={t('controls.decrease')}
                  onClick={() => setTargetMb((mb) => Math.max(1, mb - 1))}
                >
                  −
                </button>
                <button
                  type="button"
                  className="step-button"
                  aria-label={t('controls.increase')}
                  onClick={() => setTargetMb((mb) => mb + 1)}
                >
                  +
                </button>
              </div>
            </div>
          </label>

          <div className="presets">
            {SIZE_PRESETS_MB.map((mb) => (
              <button
                key={mb}
                type="button"
                className={targetMb === mb ? 'preset active' : 'preset'}
                onClick={() => setTargetMb(mb)}
              >
                {mb} MB
              </button>
            ))}
          </div>

          {hevcAvailable && (
            <label className="checkbox">
              <input type="checkbox" checked={forceH264} onChange={(e) => setForceH264(e.target.checked)} />
              <span>{t('controls.forceH264')}</span>
            </label>
          )}

          <label className="checkbox">
            <input type="checkbox" checked={stripMetadata} onChange={(e) => setStripMetadata(e.target.checked)} />
            <span>{t('controls.stripMetadata')}</span>
          </label>
        </div>

        {/* While converting, the same button pauses and resumes. A pause asked
            for while ffmpeg runs would only land between passes, so there it
            stays disabled and just says what is happening; resuming always works. */}
        <button
          type="button"
          className="convert-button"
          disabled={!file || (status === 'converting' && !paused && !pausable)}
          onClick={status === 'converting' ? togglePause : handleConvert}
        >
          {status !== 'converting'
            ? t('convert.start')
            : paused
              ? t('convert.resume')
              : pausable
                ? t('convert.pause')
                : phase === 'refining'
                  ? t('convert.refining')
                  : t('convert.converting')}
        </button>

        {status === 'converting' && (
          <div className="progress-wrap">
            {attempt > 1 && <p className="phase-note">{t('convert.refineNote', { number: attempt })}</p>}
            <div className="progress">
              <div
                className="progress-track"
                role="progressbar"
                aria-valuemin={0}
                aria-valuemax={100}
                aria-valuenow={Math.round(progress * 100)}
              >
                <div className="progress-bar" style={{ width: `${Math.round(progress * 100)}%` }} />
              </div>
              <span className="progress-label">
                {paused ? `${t('convert.paused')} · ` : ''}
                {Math.round(progress * 100)}%
              </span>
            </div>
            <div className="progress-footer">
              <span className="time-left">{!paused && timeLeft}</span>
              {/* In the Android app this page pauses once it's left, so the
                  alert would only come after the user is back. The app's own
                  background shrink (offered below the video picker) is the
                  one that alerts. */}
              {alertPermission === 'default' && !androidApp && (
                <button type="button" className="link-button" onClick={offerDoneAlert}>
                  {t('notify.offer')}
                </button>
              )}
              <button type="button" className="link-button" onClick={cancelConversion}>
                {t('convert.cancel')}
              </button>
            </div>
          </div>
        )}

        {notice && <div className="message notice">{t(notice)}</div>}

        {error && <div className="message error">{'key' in error ? t(error.key, error.params ?? {}) : error.message}</div>}

        {status === 'done' && result && resultUrl && (
          <div className={overTarget ? 'result over-target' : 'result'}>
            <p>
              {result.engine === 'unshrinkable'
                ? t('result.noShrink')
                : skippedEncode
                  ? t('result.alreadySmall')
                  : overTarget
                    ? t('result.overTarget', { target: formatBytes(result.targetSizeBytes) })
                    : t('result.done')}{' '}
              <strong>
                {skippedEncode || !file
                  ? formatBytes(result.blob.size)
                  : `${formatBytes(file.size)} → ${formatBytes(result.blob.size)} · ${t('result.smaller', { percent: percentSmaller })}`}
              </strong>
              <br />
              {overTarget && (
                <>
                  <span className="result-warning">{t('result.overTargetHint')}</span>
                  <br />
                </>
              )}
              <span className="result-detail">
                {!skippedEncode && `${codecLabel}${sizeLabel} · `}
                {result.engine === 'original'
                  ? t('result.untouched')
                  : result.engine === 'remux'
                    ? t('result.remuxed')
                    : result.engine === 'unshrinkable'
                      ? t('result.noShrinkDetail')
                      : result.engine === 'webcodecs'
                        ? result.hardwareAccelerated
                          ? t('result.webcodecs')
                          : t('result.webcodecsSoftware')
                        : t('result.ffmpeg')}
              </span>
            </p>
            {!previewFailed && (
              <video
                className="result-preview"
                src={resultUrl}
                controls
                playsInline
                preload="metadata"
                onError={() => setPreviewFailed(true)}
              />
            )}
            <div className="result-actions">
              {canShare && (
                <button type="button" className="download-button share-button" onClick={shareResult}>
                  {t('result.share')}
                </button>
              )}
              <a
                className={canShare ? 'download-button secondary' : 'download-button'}
                href={resultUrl}
                download={downloadName}
                onClick={() => void forgetResult()}
              >
                {t('result.download')}
              </a>
            </div>
            <button type="button" className="link-button" onClick={reset}>
              {t('result.convertAnother')}
            </button>
          </div>
        )}
      </main>

      {receivingShare && (
        <div className="share-scrim" role="dialog" aria-modal="true" aria-labelledby="share-dialog-title">
          <div className="share-dialog">
            <h2 id="share-dialog-title">{t('share.preparing')}</h2>
            <div className="share-dialog-status">
              <svg className="share-spinner" viewBox="0 0 48 48" aria-hidden="true">
                <circle cx="24" cy="24" r="20" fill="none" strokeWidth="4" />
              </svg>
              <span>{t('share.progress', { done: 0, total: 1 })}</span>
            </div>
            <div className="share-dialog-actions">
              <button type="button" className="share-dialog-cancel" onClick={() => cancelShareRef.current()}>
                {t('share.cancel')}
              </button>
            </div>
          </div>
        </div>
      )}

      <footer>
        <p className="footer-note">{t('footer.note')}</p>
        <div className="footer-bottom">
          <p className="footer-links">
            <a href="https://github.com/dubsector/video-shrinker" target="_blank" rel="noopener noreferrer">
              GitHub
            </a>
            <span aria-hidden="true"> · </span>
            <a href="https://dubsector.dev" target="_blank" rel="noopener noreferrer">
              dubsector.dev
            </a>
          </p>
          <p className="build-info" title={__BUILD_INFO__.date}>
            Build {__BUILD_INFO__.date.slice(0, 16).replace('T', ' ')} UTC · {__BUILD_INFO__.commit}
          </p>
        </div>
      </footer>
    </div>
  );
}

export default App;
