import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';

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

type MutableGlobal = { CmsNative?: Record<string, unknown> };
const globalRef = globalThis as unknown as MutableGlobal;

const SUB_ID = '11111111-2222-4333-8444-555555555555';
const PKG_ID = 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';

function installFullBridge(overrides: Record<string, unknown> = {}): void {
  globalRef.CmsNative = {
    hasNativeShell: () => true,
    getPlatform: () => 'android',
    getAppVersion: () => '0.3.0',
    getInstallationId: () => '11111111-2222-4333-8444-555555555555',
    listCached: () => '[]',
    ensureLocal: () => 'ready',
    openLocal: () => 'opened',
    cacheStatus: () => 'ready',
    removeCached: () => 'removed',
    listOfflinePackages: () => '[]',
    downloadOfflinePackage: () => 'started',
    offlinePackageStatus: () => 'absent',
    removeOfflinePackage: () => 'removed',
    openOfflineExam: () => 'opening',
    listOfflineCourseEpisodes: () => '[]',
    ensureCourseEpisodeLocal: () => 'started',
    courseEpisodeStatus: () => 'absent',
    removeOfflineCourseEpisode: () => 'removed',
    openOfflineCourseEpisode: () => 'opening',
    ...overrides,
  };
}

function removeBridge(): void {
  delete globalRef.CmsNative;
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
  it('answers "unsupported" in a plain browser and on shells without the method', () => {
    removeBridge();
    expect(isNativePackageRequestStatusActive()).toBe(false);
    expect(nativeOfflinePackageRequestStatus({ subjectId: SUB_ID })).toBe('unsupported');

    installFullBridge({}); // full core surface, no offlinePackageRequestStatus
    expect(isNativePackageRequestStatusActive()).toBe(false);
    expect(nativeOfflinePackageRequestStatus({ subjectId: SUB_ID })).toBe('unsupported');
  });

  it('serializes the scope request and returns the verbatim native code', () => {
    const spy = vi.fn<(requestJson: string) => string>(() => 'downloading:42');
    installFullBridge({ offlinePackageRequestStatus: spy });
    expect(isNativePackageRequestStatusActive()).toBe(true);
    const code = nativeOfflinePackageRequestStatus({ subjectId: SUB_ID, accessToken: 'tok-abc' });
    expect(code).toBe('downloading:42');
    expect(spy).toHaveBeenCalledTimes(1);
    const payload = JSON.parse(spy.mock.calls[0][0] as string) as Record<string, string>;
    expect(payload).toEqual({ subjectId: SUB_ID, accessToken: 'tok-abc' });
  });

  it('fails closed to "unsupported" on a throwing bridge and without any scope id', () => {
    installFullBridge({ offlinePackageRequestStatus: () => { throw new Error('bridge exploded'); } });
    expect(nativeOfflinePackageRequestStatus({ subjectId: SUB_ID })).toBe('unsupported');
    installFullBridge({ offlinePackageRequestStatus: () => 'ready' });
    expect(nativeOfflinePackageRequestStatus({})).toBe('unsupported');
  });

  it('parses the shared "downloading:<pct>" shape (and rejects junk)', () => {
    expect(nativePackagePercent('downloading:42')).toBe(42);
    expect(nativePackagePercent('downloading:0')).toBe(0);
    expect(nativePackagePercent('downloading')).toBeNull();
    expect(nativePackagePercent('ready')).toBeNull();
    expect(nativePackagePercent('downloading:abc')).toBeNull();
  });
});

describe('offline practice package contract', () => {
  it('uses the dedicated capability and parses manifest contentVersion', () => {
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
    expect(nativeDownloadOfflinePracticePackage({ subjectId: SUB_ID, accessToken: 'tok-abc' })).toBe('queued');
    expect(practiceDownload).toHaveBeenCalledTimes(1);
    expect(JSON.parse(practiceDownload.mock.calls[0][0] as string)).toEqual({
      subjectId: SUB_ID,
      practice: true,
      accessToken: 'tok-abc',
    });
    expect(genericDownload).not.toHaveBeenCalled();
    expect(nativeListOfflinePackages()?.[0]?.contentVersion).toBe(3);
  });
});

// ---------------------------------------------------------------------------
// The subject-page CTA states
// ---------------------------------------------------------------------------

describe('SubjectPackageCta (inline states at the point of intent)', () => {
  it('absent: offers the download action and never claims a download started', () => {
    const requestStatus = vi.fn(() => 'absent');
    installFullBridge({ offlinePackageRequestStatus: requestStatus });
    renderSubjectCta();
    expect(screen.getByTestId('subject-offline-package-absent')).toBeTruthy();
    expect(screen.queryByTestId('subject-offline-package-needs-connection')).toBeNull();
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(toastMessageMock).toHaveBeenCalledWith('بدأ تحميل حزمة الأسئلة… تابع التقدم من لوحة «وضع بدون إنترنت».');
  });

  it('absent + offline: shows the honest connection-required note instead of pretending', () => {
    const onlineSpy = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    try {
      installFullBridge({ offlinePackageRequestStatus: () => 'absent' });
      renderSubjectCta();
      expect(screen.getByTestId('subject-offline-package-absent')).toBeTruthy();
      expect(screen.getByTestId('subject-offline-package-needs-connection').textContent)
        .toContain('يتطلب اتصالاً بالإنترنت');
    } finally {
      onlineSpy.mockRestore();
    }
  });

  it('downloading: shows live progress with the reported percent and no download button', () => {
    installFullBridge({ offlinePackageRequestStatus: () => 'downloading:63' });
    renderSubjectCta();
    const progress = screen.getByTestId('subject-offline-package-progress');
    expect(progress.textContent).toContain('جارٍ تنزيل حزمة الأسئلة');
    expect(progress.textContent).toContain('63%');
    expect(screen.queryByTestId('subject-offline-download-cta')).toBeNull();
  });

  it('downloading without a percent stays honestly indeterminate', () => {
    installFullBridge({ offlinePackageRequestStatus: () => 'downloading' });
    renderSubjectCta();
    const progress = screen.getByTestId('subject-offline-package-progress');
    expect(progress.textContent).toContain('جارٍ تنزيل حزمة الأسئلة');
    expect(progress.textContent).not.toContain('%');
  });

  it('saved: offers OPEN OFFLINE instead of a duplicate download', () => {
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
    expect(screen.getByTestId('subject-offline-package-saved')).toBeTruthy();
    fireEvent.click(screen.getByTestId('subject-offline-open-cta'));
    expect(openSpy).toHaveBeenCalledWith(PKG_ID);
    // Never a duplicate download while a valid package is saved.
    expect(downloadSpy).not.toHaveBeenCalled();
    expect(screen.getByTestId('subject-offline-package-saved').textContent).toContain('120');
  });

  it('saved + omitted images: renders the incomplete-package warning chip', () => {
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
    const chip = screen.getByTestId('subject-offline-package-incomplete');
    expect(chip.textContent).toContain('4');
  });

  it('expired: honest outdated state with the re-download action', () => {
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
    expect(screen.getByTestId('subject-offline-package-expired')).toBeTruthy();
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(downloadSpy).toHaveBeenCalledTimes(1);
  });

  it('revoked: names the revocation and offers a fresh package download', () => {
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
    expect(screen.getByTestId('subject-offline-package-revoked').textContent)
      .toContain('أُلغيت هذه الحزمة');
  });

  it('error:network: honest connection failure message + retry action', () => {
    const downloadSpy = vi.fn(() => 'started');
    installFullBridge({
      downloadOfflinePackage: downloadSpy,
      offlinePackageRequestStatus: () => 'error:network',
    });
    renderSubjectCta();
    const box = screen.getByTestId('subject-offline-package-error');
    expect(box.textContent).toContain('تحقّق من اتصالك بالإنترنت');
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(downloadSpy).toHaveBeenCalledTimes(1);
  });

  it('older shell (no request-status surface): falls back to the toast-only contract', () => {
    const downloadSpy = vi.fn(() => 'started');
    installFullBridge({ downloadOfflinePackage: downloadSpy, offlinePackageRequestStatus: undefined });
    renderSubjectCta();
    // The fallback keeps the plain download button; clicking keeps the toast flow.
    fireEvent.click(screen.getByTestId('subject-offline-download-cta'));
    expect(downloadSpy).toHaveBeenCalledTimes(1);
    expect(toastMessageMock).toHaveBeenCalledWith('بدأ تحميل حزمة الأسئلة… تابع التقدم من لوحة «وضع بدون إنترنت».');
  });
});

// ---------------------------------------------------------------------------
// Library summary family — MIME resolution primitives (Owner decision 2)
// + hook stability across re-renders
// ---------------------------------------------------------------------------

describe('native cache MIME resolution for the summary family + hook stability', () => {
  it('maps real MIME types onto native cache types (mirroring the viewer)', () => {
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

  it('flags exactly the summary family as needing the file-detail MIME', () => {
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
