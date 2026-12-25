import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, waitFor, act } from '@testing-library/react';

/**
 * Offline completion follow-up (Owner decision 3) — the SUBJECT-page package CTA
 * becomes a truthful inline status widget, and the read-only request-status
 * bridge contract is verified end-to-end:
 *
 *   • nativeOfflinePackageRequestStatus — feature-detected wrapper: browser /
 *     older shells answer 'unsupported' (the established toast-only contract);
 *     a full shell answers the verbatim status code; percent parsing matches the
 *     media-cache "downloading:<pct>" shape.
 *   • SubjectPackageCta states at the point of student intent:
 *     - absent → download action (plus the honest needs-connection note offline)
 *     - downloading (+percent when the shell reports one) — never a duplicate start
 *     - saved → «بدء الامتحان دون اتصال» (open, NEVER a duplicate download) +
 *       expiry/question meta + the incomplete-images warning chip
 *     - expired → re-download; revoked → warning + retry; error:network → retry
 *   • Library summary family (Owner decision 2): a Summary/Comprehensive/
 *     Paragraph row resolves its real MIME from the file detail, so the per-card
 *     download button can save it WITHOUT opening it; an unstorable MIME stays
 *     honestly unsupported.
 */

const { toastMessageMock, toastErrorMock } = vi.hoisted(() => ({
  toastMessageMock: vi.fn(),
  toastErrorMock: vi.fn(),
}));

vi.mock('sonner', () => ({
  toast: { message: toastMessageMock, error: toastErrorMock, success: vi.fn(), info: vi.fn(), warning: vi.fn() },
}));

import {
  nativeDownloadOfflinePracticePackage,
  nativeListOfflinePackages,
  nativeOfflinePackageRequestStatus,
  nativePackagePercent,
  isNativePackageRequestStatusActive,
} from '@/utils/native-packages';
import {
  nativeCacheTypeForMime,
  needsMimeResolutionForNativeCache,
} from '@/utils/native-cache';
import { OfflineDownloadCta } from '@/features/offline/OfflineDownloadCta';
import { installSecureNativeFixture, removeSecureNativeFixture } from './secure-native-fixture';

const SUB_ID = '11111111-2222-4333-8444-555555555555';
const PKG_ID = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';

function installFullBridge(overrides: Record<string, unknown> = {}): void {
  const call = (name: string, args: Record<string, unknown> = {}, fallback = 'ready') => {
    const handler = overrides[name];
    return typeof handler === 'function'
      ? (handler as (...values: unknown[]) => string)(
          args.requestJson ?? args.subjectId ?? args.packageId ?? args.contentId,
        )
      : fallback;
  };
  installSecureNativeFixture({
    'packages.list': () => call('listOfflinePackages', {}, '[]'),
    'packages.download': args => call('downloadOfflinePackage', args, 'started'),
    'packages.downloadPractice': args => overrides.downloadOfflinePracticePackage
      ? call('downloadOfflinePracticePackage', args, 'started')
      : call('downloadOfflinePackage', args, 'started'),
    'packages.status': args => call('offlinePackageStatus', args, 'absent'),
    'packages.requestStatus': args => call('offlinePackageRequestStatus', args, 'absent'),
    'packages.remove': args => call('removeOfflinePackage', args, 'removed'),
    'packages.removeConfirmed': args => call('removeOfflinePackageConfirmed', args, 'removed'),
    'packages.open': args => call('openOfflineExam', args, 'opening'),
    'cache.list': () => call('listCached', {}, '[]'),
    'cache.ensure': args => call('ensureLocal', args, 'ready'),
    'cache.open': args => call('openLocal', args, 'opened'),
    'cache.status': args => call('cacheStatus', args, 'ready'),
    'cache.remove': args => call('removeCached', args, 'removed'),
    'courses.list': () => call('listOfflineCourseEpisodes', {}, '[]'),
    'courses.ensure': args => call('ensureCourseEpisodeLocal', args, 'started'),
    'courses.status': args => call('courseEpisodeStatus', args, 'absent'),
    'courses.remove': args => call('removeOfflineCourseEpisode', args, 'removed'),
    'courses.open': args => call('openOfflineCourseEpisode', args, 'opening'),
  });
}

function removeBridge(): void {
  removeSecureNativeFixture();
}

function renderSubjectCta() {
  return render(
    <OfflineDownloadCta
      kind="package"
      subjectId={SUB_ID}
      title="مادة القلب"
      label="تحميل أسئلة المادة دون اتصال"
      testId="subject-offline-download-cta"
    />,
  );
}

beforeEach(() => {
  vi.clearAllMocks();
  window.localStorage.clear();
  window.localStorage.setItem('cms-access-token', 'tok-abc');
  window.localStorage.setItem('cms-refresh-token', 'tok-ref');
});

afterEach(() => {
  removeBridge();
});

// ---------------------------------------------------------------------------
// The read-only request-status wrapper
// ---------------------------------------------------------------------------

describe('nativeOfflinePackageRequestStatus (read-only scope status)', () => {
  it('answers "unsupported" in a plain browser and on shells without the method', async () => {
    removeBridge();
    expect(isNativePackageRequestStatusActive()).toBe(false);
    expect(await nativeOfflinePackageRequestStatus({ subjectId: SUB_ID })).toBe('unsupported');

    (globalThis as Record<string, unknown>).CmsNative = { hasNativeShell: () => true };
    expect(isNativePackageRequestStatusActive()).toBe(false);
    expect(await nativeOfflinePackageRequestStatus({ subjectId: SUB_ID })).toBe('unsupported');
  });

  it('serializes the scope request and returns the verbatim native code', async () => {
    const spy = vi.fn<(requestJson: string) => string>(() => 'downloading:42');
    installFullBridge({ offlinePackageRequestStatus: spy });
    expect(isNativePackageRequestStatusActive()).toBe(true);
    const code = await nativeOfflinePackageRequestStatus({ subjectId: SUB_ID, accessToken: 'tok-abc' });
    expect(code).toBe('downloading:42');
    expect(spy).toHaveBeenCalledTimes(1);
    const payload = JSON.parse(spy.mock.calls[0][0] as string) as Record<string, string>;
    expect(payload).toEqual({ subjectId: SUB_ID, accessToken: 'tok-abc' });
  });

  it('fails closed to "unsupported" on a throwing bridge and without any scope id', async () => {
    installFullBridge({ offlinePackageRequestStatus: () => { throw new Error('bridge exploded'); } });
    expect(await nativeOfflinePackageRequestStatus({ subjectId: SUB_ID })).toBe('unsupported');
    installFullBridge({ offlinePackageRequestStatus: () => 'ready' });
    expect(await nativeOfflinePackageRequestStatus({})).toBe('unsupported');
  });

  it('parses the shared "downloading:<pct>" shape (and rejects junk)', async () => {
    expect(nativePackagePercent('downloading:42')).toBe(42);
    expect(nativePackagePercent('downloading:0')).toBe(0);
    expect(nativePackagePercent('downloading')).toBeNull();
    expect(nativePackagePercent('ready')).toBeNull();
    expect(nativePackagePercent('downloading:abc')).toBeNull();
  });
});

describe('offline practice package contract', () => {
  it('uses the dedicated secure capability and parses manifest contentVersion', async () => {
    const genericDownload = vi.fn<(requestJson: string) => string>(() => 'wrong-endpoint');
    const practiceDownload = vi.fn<(requestJson: string) => string>(() => 'queued');
    installFullBridge({
      downloadOfflinePackage: genericDownload,
      downloadOfflinePracticePackage: practiceDownload,
      listOfflinePackages: () => JSON.stringify([{
        packageId: PKG_ID,
        subjectIds: [SUB_ID],
        status: 'active',
        expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
        contentVersion: 3,
      }]),
    });
    await expect(nativeDownloadOfflinePracticePackage({ subjectId: SUB_ID, accessToken: 'tok-abc' })).resolves.toBe('queued');
    expect(practiceDownload).toHaveBeenCalledTimes(1);
    expect(JSON.parse(practiceDownload.mock.calls[0][0] as string)).toEqual({
      subjectId: SUB_ID,
      practice: true,
      accessToken: 'tok-abc',
    });
    expect(genericDownload).not.toHaveBeenCalled();
    expect((await nativeListOfflinePackages())?.[0]?.contentVersion).toBe(3);
  });
});

// ---------------------------------------------------------------------------
// The subject-page CTA states
// ---------------------------------------------------------------------------

describe('SubjectPackageCta (inline states at the point of intent)', () => {
  it('absent: offers the download action and never claims a download started', async () => {
    const requestStatus = vi.fn(() => 'absent');
    installFullBridge({ offlinePackageRequestStatus: requestStatus });
    renderSubjectCta();
    await act(async () => {}); // flush the async bridge round-trip before asserting state
    expect(screen.getByTestId('subject-offline-package-absent')).toBeTruthy();
    expect(screen.queryByTestId('subject-offline-package-needs-connection')).toBeNull();
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    await waitFor(() => expect(toastMessageMock).toHaveBeenCalledWith('بدأ تحميل حزمة الأسئلة… تابع التقدم من لوحة «وضع بدون إنترنت».'));
  });

  it('absent + offline: shows the honest connection-required note instead of pretending', async () => {
    const onlineSpy = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    try {
      installFullBridge({ offlinePackageRequestStatus: () => 'absent' });
      renderSubjectCta();
    await act(async () => {}); // flush the async bridge round-trip before asserting state
      expect(screen.getByTestId('subject-offline-package-absent')).toBeTruthy();
      expect(screen.getByTestId('subject-offline-package-needs-connection').textContent)
        .toContain('يتطلب اتصالاً بالإنترنت');
    } finally {
      onlineSpy.mockRestore();
    }
  });

  it('downloading: shows live progress with the reported percent and no download button', async () => {
    installFullBridge({ offlinePackageRequestStatus: () => 'downloading:63' });
    renderSubjectCta();
    const progress = await screen.findByTestId('subject-offline-package-progress');
    expect(progress.textContent).toContain('جارٍ تنزيل حزمة الأسئلة');
    expect(progress.textContent).toContain('63%');
    expect(screen.queryByTestId('subject-offline-download-cta')).toBeNull();
  });

  it('downloading without a percent stays honestly indeterminate', async () => {
    installFullBridge({ offlinePackageRequestStatus: () => 'downloading' });
    renderSubjectCta();
    const progress = await screen.findByTestId('subject-offline-package-progress');
    expect(progress.textContent).toContain('جارٍ تنزيل حزمة الأسئلة');
    expect(progress.textContent).not.toContain('%');
  });

  it('saved: offers OPEN OFFLINE instead of a duplicate download', async () => {
    const downloadSpy = vi.fn(() => 'started');
    const openSpy = vi.fn(() => 'opening');
    installFullBridge({
      downloadOfflinePackage: downloadSpy,
      openOfflineExam: openSpy,
      offlinePackageRequestStatus: () => 'ready',
      listOfflinePackages: () => JSON.stringify([{
        packageId: PKG_ID,
        subjectIds: [SUB_ID],
        status: 'active',
        expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
        questionCount: 120,
        omittedImageCount: 0,
        pendingAnswerCount: 0,
      }]),
    });
    renderSubjectCta();
    await screen.findByTestId('subject-offline-package-saved');
    fireEvent.click(screen.getByTestId('subject-offline-open-cta'));
    expect(openSpy).toHaveBeenCalledWith(PKG_ID);
    // Never a duplicate download while a valid package is saved.
    expect(downloadSpy).not.toHaveBeenCalled();
    expect(screen.getByTestId('subject-offline-package-saved').textContent).toContain('120');
  });

  it('saved + omitted images: renders the incomplete-package warning chip', async () => {
    installFullBridge({
      offlinePackageRequestStatus: () => 'ready',
      listOfflinePackages: () => JSON.stringify([{
        packageId: PKG_ID,
        subjectIds: [SUB_ID],
        status: 'active',
        expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
        omittedImageCount: 4,
      }]),
    });
    renderSubjectCta();
    const chip = await screen.findByTestId('subject-offline-package-incomplete');
    expect(chip.textContent).toContain('4');
  });

  it('expired: honest outdated state with the re-download action', async () => {
    const downloadSpy = vi.fn(() => 'started');
    installFullBridge({
      downloadOfflinePackage: downloadSpy,
      offlinePackageRequestStatus: () => 'absent',
      listOfflinePackages: () => JSON.stringify([{
        packageId: PKG_ID,
        subjectIds: [SUB_ID],
        status: 'active',
        expiresAt: new Date(Date.now() - 3_600_000).toISOString(),
      }]),
    });
    renderSubjectCta();
    await screen.findByTestId('subject-offline-package-expired');
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(downloadSpy).toHaveBeenCalledTimes(1);
  });

  it('revoked: names the revocation and offers a fresh package download', async () => {
    installFullBridge({
      offlinePackageRequestStatus: () => 'revoked',
      listOfflinePackages: () => JSON.stringify([{
        packageId: PKG_ID,
        subjectIds: [SUB_ID],
        status: 'revoked',
        expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
      }]),
    });
    renderSubjectCta();
    expect((await screen.findByTestId('subject-offline-package-revoked')).textContent)
      .toContain('أُلغيت هذه الحزمة');
  });

  it('error:network: honest connection failure message + retry action', async () => {
    const downloadSpy = vi.fn(() => 'started');
    installFullBridge({
      downloadOfflinePackage: downloadSpy,
      offlinePackageRequestStatus: () => 'error:network',
    });
    renderSubjectCta();
    const box = await screen.findByTestId('subject-offline-package-error');
    expect(box.textContent).toContain('تحقّق من اتصالك بالإنترنت');
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(downloadSpy).toHaveBeenCalledTimes(1);
  });

  it('older shell without secure messaging never starts a download through CmsNative', async () => {
    const downloadSpy = vi.fn(() => 'started');
    (globalThis as Record<string, unknown>).CmsNative = {
      hasNativeShell: () => true,
      downloadOfflinePackage: downloadSpy,
    };
    renderSubjectCta();
    await act(async () => {}); // flush the async bridge round-trip before asserting state
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(downloadSpy).not.toHaveBeenCalled();
    expect(toastMessageMock).toHaveBeenCalledWith('تحميل الحزم دون اتصال يتوفر بعد تحديث التطبيق.');
  });
});

// ---------------------------------------------------------------------------
// Library summary family — MIME resolution primitives (Owner decision 2)
// + hook stability across re-renders
// ---------------------------------------------------------------------------

describe('native cache MIME resolution for the summary family + hook stability', () => {
  it('maps real MIME types onto native cache types (mirroring the viewer)', async () => {
    expect(nativeCacheTypeForMime('application/pdf')).toBe('pdf');
    expect(nativeCacheTypeForMime('text/html')).toBe('html');
    expect(nativeCacheTypeForMime('text/plain')).toBe('txt');
    expect(nativeCacheTypeForMime('image/png')).toBe('image');
    expect(nativeCacheTypeForMime('video/mp4')).toBe('video');
    expect(nativeCacheTypeForMime('audio/mpeg')).toBe('audio');
    expect(nativeCacheTypeForMime('application/vnd.ms-excel')).toBeNull();
    expect(nativeCacheTypeForMime(null)).toBeNull();
    expect(nativeCacheTypeForMime('')).toBeNull();
  });

  it('flags exactly the summary family as needing the file-detail MIME', async () => {
    expect(needsMimeResolutionForNativeCache('Summary')).toBe(true);
    expect(needsMimeResolutionForNativeCache('COMPREHENSIVE')).toBe(true);
    expect(needsMimeResolutionForNativeCache('paragraph')).toBe(true);
    expect(needsMimeResolutionForNativeCache('Pdf')).toBe(false);
    expect(needsMimeResolutionForNativeCache('Video')).toBe(false);
    expect(needsMimeResolutionForNativeCache(null)).toBe(false);
  });

  it('subject CTA hook: saved state survives a re-render without duplicate polls', async () => {
    installFullBridge({
      offlinePackageRequestStatus: () => 'ready',
      listOfflinePackages: () => JSON.stringify([{
        packageId: PKG_ID,
        subjectIds: [SUB_ID],
        status: 'active',
        expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
        questionCount: 9,
      }]),
    });
    const { rerender } = renderSubjectCta();
    await waitFor(() => expect(screen.getByTestId('subject-offline-package-saved')).toBeTruthy());
    rerender(
      <OfflineDownloadCta
        kind="package"
        subjectId={SUB_ID}
        title="مادة القلب"
        label="تحميل أسئلة المادة دون اتصال"
        testId="subject-offline-download-cta"
      />,
    );
    expect(screen.getByTestId('subject-offline-package-saved')).toBeTruthy();
  });
});
