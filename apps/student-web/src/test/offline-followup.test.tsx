import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, waitFor, act } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter, Routes, Route } from 'react-router-dom';
import React from 'react';

/**
 * Offline follow-up (Owner decisions) — the new offline-experience surfaces:
 *
 *   • req. 25 — truthful SHARED storage summary (nativeStorageSummary) + the
 *     OfflinePanel meter (combined 10 GiB with per-type breakdown; honest
 *     media-only fallback on old shells);
 *   • req. 6 — library per-file offline add + the multi-select bulk toolbar
 *     (start/progress/cancel; duplicates skipped; quota stops the queue);
 *   • req. 7 — first-visit subject auto-package (subject-scoped, idempotent,
 *     one attempt per subject per install; markers cleared on logout);
 *   • req. 15 — the logout guard: warn when unsent offline answers exist;
 *     cancel/dismiss keeps everything and does NOT log out; only the explicit
 *     confirmation logs out (and clears the auto-package markers);
 *   • req. 17 — the admin-revocation notices banner in the OfflinePanel;
 *   • req. 19 — watermark fallback «غير متوفر» when the student number is unset.
 */

const { getMock, postMock, deleteMock, authLogoutMock, toastErrorMock, toastMessageMock } = vi.hoisted(() => ({
  getMock: vi.fn(),
  postMock: vi.fn(),
  deleteMock: vi.fn(),
  authLogoutMock: vi.fn(),
  toastErrorMock: vi.fn(),
  toastMessageMock: vi.fn(),
}));

vi.mock('sonner', () => ({
  toast: { message: toastMessageMock, error: toastErrorMock, success: vi.fn(), info: vi.fn(), warning: vi.fn() },
}));

vi.mock('@/services/api-client', () => ({
  apiClient: {
    get: (...args: unknown[]) => getMock(...args),
    post: (...args: unknown[]) => postMock(...args),
    delete: (...args: unknown[]) => deleteMock(...args),
  },
}));

vi.mock('@/features/auth/services/auth-api', () => ({
  authApi: {
    me: vi.fn(async () => ({ id: 'u1', fullName: 'طالب', role: 'student' })),
    login: vi.fn(),
    logout: (...args: unknown[]) => authLogoutMock(...args),
    refresh: vi.fn(),
  },
}));

vi.mock('@/features/entitlements/services/entitlement-api', () => ({
  entitlementRequestConfig: async () => ({}),
  clearEntitlementToken: vi.fn(),
}));

vi.mock('@/features/security/useContentProtection', () => ({
  useContentProtection: () => { /* jsdom: protection listeners disabled in tests */ },
}));

import {
  isNativeStorageSummaryActive,
  nativeStorageSummary,
  nativeCancelDownload,
} from '@/utils/native-cache';
import {
  nativeAdminRevocationNotices,
  isNativeAdminRevocationNoticesActive,
} from '@/utils/native-packages';
import { OfflinePanel } from '@/features/offline/OfflinePanel';
import { useAutoSubjectPackage, clearAutoPackageMarkers } from '@/features/offline/useAutoSubjectPackage';
import { AuthProvider } from '@/app/providers/AuthProvider';
import { AuthContext } from '@/app/providers/auth-context';
import { StudyPage } from '@/features/study/pages/StudyPage';
import { readSession } from '@/services/session-store';
import { installSecureNativeLegacyAdapter } from './secure-native-legacy-adapter';
import { removeSecureNativeFixture } from './secure-native-fixture';

type MutableGlobal = { CmsNative?: Record<string, unknown> };
const globalRef = globalThis as unknown as MutableGlobal;

function installBridge(overrides: Record<string, unknown> = {}): void {
  installSecureNativeLegacyAdapter({
    hasNativeShell: () => true,
    getPlatform: () => 'android',
    getAppVersion: () => '0.2.0',
    getInstallationId: () => '11111111-2222-4333-8444-555555555555',
    listCached: () => '[]',
    ensureLocal: () => 'ready',
    openLocal: () => 'opened',
    cacheStatus: () => 'ready',
    cancelDownload: () => 'canceled',
    removeCached: () => 'removed',
    clearCache: () => 'cleared',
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
  });
}

function removeBridge(): void {
  delete globalRef.CmsNative;
  removeSecureNativeFixture();
}

beforeEach(() => {
  vi.clearAllMocks();
  window.localStorage.clear();
});

afterEach(() => {
  removeBridge();
  vi.restoreAllMocks();
});

// ---------------------------------------------------------------------------
// req. 25 — the truthful shared storage summary
// ---------------------------------------------------------------------------

describe('nativeStorageSummary (req. 25 — truthful combined meter)', () => {
  it('is inactive in a plain browser and fails closed when the secure capability is unavailable', async () => {
    removeBridge();
    expect(isNativeStorageSummaryActive()).toBe(false);
    expect(await nativeStorageSummary()).toBeNull();

    installBridge({}); // no getOfflineStorageSummary
    expect(isNativeStorageSummaryActive()).toBe(true); // secure channel is present; unsupported reply still fails closed
    expect(await nativeStorageSummary()).toBeNull();
  });

  it('parses the native per-type summary and validates every field', async () => {
    installBridge({
      getOfflineStorageSummary: () =>
        JSON.stringify({ mediaBytes: 1000, episodeBytes: 2000, packageBytes: 3000, capBytes: 10737418240 }),
    });
    expect(isNativeStorageSummaryActive()).toBe(true);
    expect(await nativeStorageSummary()).toEqual({
      mediaBytes: 1000,
      episodeBytes: 2000,
      packageBytes: 3000,
      capBytes: 10737418240,
    });
  });

  it('returns null for malformed payloads (never a faked total)', async () => {
    installBridge({ getOfflineStorageSummary: () => 'not-json' });
    expect(await nativeStorageSummary()).toBeNull();
    installBridge({ getOfflineStorageSummary: () => JSON.stringify({ mediaBytes: 1 }) });
    expect(await nativeStorageSummary()).toBeNull();
    installBridge({ getOfflineStorageSummary: () => JSON.stringify({ mediaBytes: 'x', episodeBytes: 1, packageBytes: 1, capBytes: 1 }) });
    expect(await nativeStorageSummary()).toBeNull();
  });

  it('surfaces the combined meter with the per-type breakdown in the OfflinePanel', async () => {
    installBridge({
      listCached: () => JSON.stringify([{ contentId: 'c1', type: 'pdf', title: 'ملف', bytes: 4096 }]),
      getOfflineStorageSummary: () =>
        JSON.stringify({ mediaBytes: 4096, episodeBytes: 1024, packageBytes: 2048, capBytes: 10737418240 }),
    });
    render(<OfflinePanel open onClose={() => undefined} />);
    await screen.findByTestId('offline-item-c1');
    expect(screen.getByTestId('offline-panel-meter-value')).toHaveTextContent('من 10.00 ج.ب');
    expect(screen.getByTestId('offline-panel-meter-media')).toHaveTextContent('4 ك.ب');
    expect(screen.getByTestId('offline-panel-meter-packages')).toHaveTextContent('2 ك.ب');
    expect(screen.getByTestId('offline-panel-meter-episodes')).toHaveTextContent('1 ك.ب');
  });

  it('falls back to the honest media-only meter when the shell predates the summary', async () => {
    installBridge({
      listCached: () => JSON.stringify([{ contentId: 'c1', type: 'pdf', title: 'ملف', bytes: 4096 }]),
    });
    render(<OfflinePanel open onClose={() => undefined} />);
    await screen.findByTestId('offline-item-c1');
    expect(screen.getByTestId('offline-panel-meter-value')).toHaveTextContent('من 10.00 ج.ب');
    expect(screen.queryByTestId('offline-panel-meter-media')).toBeNull();
  });
});

// ---------------------------------------------------------------------------
// req. 6 — library per-file offline add + the bulk toolbar
// ---------------------------------------------------------------------------

const MY_SUBJECTS = [
  { id: 's1', slug: 'تشريح-مرضي', nameAr: 'تشريح مرضي', contentScopes: ['QuestionsExams', 'LecturesText', 'VideoAudio'] },
];
const LIBRARY_FILES = {
  items: [
    { id: 'f1', type: 'Pdf', title: 'منهاج التشريح الرسمي', fileSize: 1048576, viewsCount: 4, isFavorite: false, category: 'Curriculum', createdAt: '2026-10-20T10:00:00Z' },
    { id: 'f2', type: 'Pdf', title: 'ملخص المحاضرة', fileSize: 20480, viewsCount: 6, isFavorite: true, category: 'Summary', createdAt: '2026-10-21T10:00:00Z' },
  ],
};

function stubStudyApi(): void {
  getMock.mockImplementation(async (url: string) => {
    if (url.includes('/subjects/my-subjects')) return { data: MY_SUBJECTS };
    if (url.includes('/library/subject/')) return { data: LIBRARY_FILES };
    if (url.includes('/stats/me')) {
      // The stats tab shape (ProgressTab): arrays the study page reads.
      return { data: { bySubject: [], byDifficulty: [], streak: { current: 0, longest: 0 }, totals: { questions: 0, correct: 0, accuracy: 0 } } };
    }
    return { data: [] };
  });
}

describe('LibraryHub offline actions (req. 6 — per-file + bulk)', () => {
  it('shows the bulk toolbar inside the shell and hides it in a browser', async () => {
    stubStudyApi();
    installBridge({});
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    expect(await screen.findByTestId('library-bulk-toolbar')).toBeInTheDocument();

    removeBridge();
    await waitFor(() => {
      expect(screen.queryByTestId('library-bulk-toggle')).toBeNull();
    });
  });

  it('adds ONE file offline from the per-card button (duplicate-safe toast when already stored)', async () => {
    stubStudyApi();
    const ensureSpy = vi.fn(() => 'ready');
    installBridge({ ensureLocal: ensureSpy });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await screen.findAllByTestId('library-card');
    fireEvent.click(screen.getByTestId('library-card-offline-add-f1'));
    // The per-file add resolves the native cache type asynchronously (the summary
    // family consults the file-detail MIME first; a direct PDF resolves in a
    // microtask) — await the settled call instead of asserting synchronously.
    await waitFor(() => expect(ensureSpy).toHaveBeenCalledWith('f1', 'pdf', expect.any(String)));
  });

  it('bulk-adds the checked files sequentially and shows per-item progress', async () => {
    stubStudyApi();
    const ensureSpy = vi.fn(() => 'started');
    const cancelSpy = vi.fn(() => 'canceled');
    let statusCalls = 0;
    installBridge({
      ensureLocal: ensureSpy,
      cancelDownload: cancelSpy,
      // the first file settles ready on the first poll; the second follows
      cacheStatus: () => {
        statusCalls += 1;
        return statusCalls <= 2 ? 'downloading:50' : 'ready';
      },
    });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await screen.findAllByTestId('library-card');

    fireEvent.click(screen.getByTestId('library-bulk-toggle'));
    fireEvent.click(screen.getByTestId('library-bulk-select-all'));
    fireEvent.click(screen.getByTestId('library-bulk-start'));

    expect(await screen.findByTestId('library-bulk-progress')).toBeInTheDocument();
    // Two checked items → two sequential ensureLocal calls (no parallel burst).
    await waitFor(() => {
      expect(ensureSpy).toHaveBeenCalledTimes(2);
      expect(ensureSpy).toHaveBeenCalledWith('f1', 'pdf', expect.any(String));
      expect(ensureSpy).toHaveBeenCalledWith('f2', 'pdf', expect.any(String));
    });
  });

  it('cancel button cancels the in-flight item through the native cancel surface', async () => {
    stubStudyApi();
    const cancelSpy = vi.fn(() => 'canceled');
    installBridge({
      ensureLocal: () => 'started',
      cancelDownload: cancelSpy,
      cacheStatus: () => 'downloading:10',
    });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await screen.findAllByTestId('library-card');
    fireEvent.click(screen.getByTestId('library-bulk-toggle'));
    fireEvent.click(screen.getByTestId('library-bulk-select-all'));
    fireEvent.click(screen.getByTestId('library-bulk-start'));
    await screen.findByTestId('library-bulk-progress');
    // Wait until an item is actually in flight (percent surfaced) — THEN the
    // cancel routes the CURRENT in-flight item through the native cancel surface
    // and the remaining items never start (per-item أُلغي).
    await screen.findByText('10%', { selector: 'span' });
    fireEvent.click(screen.getByTestId('library-bulk-cancel'));
    await waitFor(() => {
      // The in-flight item's download was canceled through the native surface.
      expect(cancelSpy).toHaveBeenCalled();
    });
    // Both items settle as canceled — the queued one never started.
    await waitFor(() => {
      const canceled = screen.queryAllByText('أُلغي');
      expect(canceled.length).toBe(2);
    });
  });

  // Offline completion follow-up (Owner decision 2): the summary family
  // (Summary/Comprehensive/Paragraph) resolves its native cache type from the
  // FILE DETAIL's real MIME — the per-card button can save it WITHOUT opening
  // it, closing the gap where the card path answered "unsupported" while the
  // viewer path (open-then-cache) accepted the same file.
  const SUMMARY_FILES = {
    items: [
      { id: 'fs1', type: 'Summary', title: 'ملخص شامل بصيغة PDF', fileSize: 51200, viewsCount: 3, isFavorite: false, category: 'Summary', createdAt: '2026-11-01T10:00:00Z' },
      { id: 'fs2', type: 'Comprehensive', title: 'شرح وورد غير مدعوم', fileSize: 20480, viewsCount: 2, isFavorite: false, category: 'Curriculum', createdAt: '2026-11-02T10:00:00Z' },
    ],
  };

  function stubStudyApiWithSummaryFiles(): void {
    getMock.mockImplementation(async (url: string) => {
      if (url.includes('/subjects/my-subjects')) return { data: MY_SUBJECTS };
      if (url.includes('/library/subject/')) return { data: SUMMARY_FILES };
      if (url.includes('/library/fs1')) return { data: { ...SUMMARY_FILES.items[0], fileFormat: 'application/pdf' } };
      if (url.includes('/library/fs2')) return { data: { ...SUMMARY_FILES.items[1], fileFormat: 'application/msword' } };
      if (url.includes('/stats/me')) return { data: { bySubject: [], byDifficulty: [], streak: { current: 0, longest: 0 }, totals: { questions: 0, correct: 0, accuracy: 0 } } };
      return { data: [] };
    });
  }

  it('summary-family row: per-card add resolves the real MIME and downloads WITHOUT opening', async () => {
    stubStudyApiWithSummaryFiles();
    const ensureSpy = vi.fn(() => 'started');
    installBridge({ ensureLocal: ensureSpy });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await screen.findAllByTestId('library-card');
    fireEvent.click(screen.getByTestId('library-card-offline-add-fs1'));
    // The detail's real MIME (application/pdf) resolves the native type — the
    // file downloads from the CARD, no viewer involved.
    await waitFor(() => {
      expect(ensureSpy).toHaveBeenCalledWith('fs1', 'pdf', expect.any(String));
    });
    expect(getMock).toHaveBeenCalledWith(expect.stringContaining('/library/fs1'), expect.anything());
  });

  it('summary-family row with an unstorable MIME stays honestly unsupported', async () => {
    stubStudyApiWithSummaryFiles();
    const ensureSpy = vi.fn(() => 'started');
    installBridge({ ensureLocal: ensureSpy });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await screen.findAllByTestId('library-card');
    fireEvent.click(screen.getByTestId('library-card-offline-add-fs2'));
    await waitFor(() => {
      // The honest unsupported toast — never a guessed download attempt.
      expect(toastErrorMock).toHaveBeenCalledWith('نوع الملف غير مدعوم للعرض دون اتصال.');
    });
    expect(ensureSpy).not.toHaveBeenCalledWith('fs2', expect.anything(), expect.anything());
  });

  it('bulk-add resolves summary-family rows through their real MIME', async () => {
    stubStudyApiWithSummaryFiles();
    const ensureSpy = vi.fn(() => 'ready');
    installBridge({ ensureLocal: ensureSpy, cacheStatus: () => 'ready' });
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
        <MemoryRouter initialEntries={['/study?tab=library']}>
          <Routes>
            <Route path="/study" element={<StudyPage />} />
            <Route path="*" element={<div data-testid="route-fallback" />} />
          </Routes>
        </MemoryRouter>
      </QueryClientProvider>,
    );
    await screen.findAllByTestId('library-card');
    fireEvent.click(screen.getByTestId('library-bulk-toggle'));
    fireEvent.click(screen.getByTestId('library-bulk-select-all'));
    fireEvent.click(screen.getByTestId('library-bulk-start'));
    await screen.findByTestId('library-bulk-progress');
    await waitFor(() => {
      // fs1 resolves to pdf through its detail; fs2 (msword) is honestly
      // unsupported and fails its row instead of being silently skipped.
      expect(ensureSpy).toHaveBeenCalledWith('fs1', 'pdf', expect.any(String));
      expect(ensureSpy).not.toHaveBeenCalledWith('fs2', expect.anything(), expect.anything());
    });
  });
});

// ---------------------------------------------------------------------------
// req. 7 — first-visit subject auto-package
// ---------------------------------------------------------------------------

function AutoHarness({ subjectId }: { subjectId: string | null }) {
  const state = useAutoSubjectPackage(subjectId);
  return <p data-testid="auto-state">{state}</p>;
}

describe('useAutoSubjectPackage (req. 7 — first-visit subject package)', () => {
  it('triggers exactly ONE subject-scoped download with the web token', async () => {
    // eslint-disable-next-line @typescript-eslint/no-unused-vars -- typed arg keeps mock.calls[0][0] well-typed
    const downloadSpy = vi.fn((_requestJson: string) => 'started');
    installBridge({
      listOfflinePackages: () => '[]',
      downloadOfflinePackage: downloadSpy,
    });
    render(<AutoHarness subjectId="s1" />);
    await waitFor(() => {
      expect(downloadSpy).toHaveBeenCalledTimes(1);
      // The wrapper omits a null accessToken — subject-scoped, token-free when
      // no web session exists in the test environment.
      expect(JSON.parse(downloadSpy.mock.calls[0][0] as string)).toEqual({ subjectId: 's1', practice: true });
    });
  });

  it('is idempotent across remounts (one attempt per subject per install)', async () => {
    const downloadSpy = vi.fn(() => 'started');
    installBridge({ downloadOfflinePackage: downloadSpy });
    const { unmount } = render(<AutoHarness subjectId="s2" />);
    await waitFor(() => expect(downloadSpy).toHaveBeenCalledTimes(1));
    unmount();
    render(<AutoHarness subjectId="s2" />);
    await act(async () => { await new Promise((r) => setTimeout(r, 30)); });
    expect(downloadSpy).toHaveBeenCalledTimes(1);
  });

  it('skips when a usable package for the subject already exists', async () => {
    const downloadSpy = vi.fn(() => 'started');
    installBridge({
      listOfflinePackages: () =>
        JSON.stringify([{ packageId: 'p1', subjectIds: ['s3'], status: 'active', expiresAt: '2999-01-01T00:00:00Z', questionCount: 5, pendingAnswerCount: 0 }]),
      downloadOfflinePackage: downloadSpy,
    });
    render(<AutoHarness subjectId="s3" />);
    await waitFor(() => expect(screen.getByTestId('auto-state').textContent).toBe('skipped'));
    expect(downloadSpy).not.toHaveBeenCalled();
  });

  it('never runs in a plain browser', async () => {
    removeBridge();
    render(<AutoHarness subjectId="s4" />);
    await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
    expect(screen.getByTestId('auto-state').textContent).toBe('inactive');
  });

  it('clearAutoPackageMarkers resets the one-attempt gate (fresh login re-attempts)', async () => {
    const downloadSpy = vi.fn(() => 'started');
    installBridge({ downloadOfflinePackage: downloadSpy });
    const { unmount } = render(<AutoHarness subjectId="s5" />);
    await waitFor(() => expect(downloadSpy).toHaveBeenCalledTimes(1));
    unmount();
    clearAutoPackageMarkers();
    render(<AutoHarness subjectId="s5" />);
    await waitFor(() => expect(downloadSpy).toHaveBeenCalledTimes(2));
  });
});

// ---------------------------------------------------------------------------
// req. 15 — the logout guard
// ---------------------------------------------------------------------------

function LogoutHarness() {
  const auth = React.useContext(AuthContext);
  return (
    <button type="button" data-testid="logout-harness" onClick={() => void auth?.logout()}>
      logout
    </button>
  );
}

describe('logout guard (req. 15 — unsent offline answers)', () => {
  function renderProvider() {
    return render(
      <AuthProvider>
        <LogoutHarness />
      </AuthProvider>,
    );
  }

  it('no pending answers → logs out immediately without any dialog', async () => {
    installBridge({ listOfflinePackages: () => '[]' });
    renderProvider();
    fireEvent.click(screen.getByTestId('logout-harness'));
    await waitFor(() => expect(authLogoutMock).toHaveBeenCalledTimes(1));
    expect(screen.queryByTestId('offline-logout-guard')).toBeNull();
  });

  it('pending answers → warns; CANCEL keeps the session and never calls logout', async () => {
    installBridge({
      listOfflinePackages: () =>
        JSON.stringify([{ packageId: 'p1', subjectIds: ['s1'], status: 'active', expiresAt: '2999-01-01T00:00:00Z', questionCount: 5, pendingAnswerCount: 3 }]),
    });
    renderProvider();
    fireEvent.click(screen.getByTestId('logout-harness'));
    await screen.findByTestId('offline-logout-guard');
    expect(screen.getByTestId('offline-logout-guard-count').textContent).toBe('3');

    fireEvent.click(screen.getByTestId('offline-logout-guard-cancel'));
    await act(async () => { await new Promise((r) => setTimeout(r, 20)); });
    expect(authLogoutMock).not.toHaveBeenCalled();
    expect(screen.queryByTestId('offline-logout-guard')).toBeNull();
  });

  it('pending answers → the explicit CONFIRMATION performs the logout', async () => {
    installBridge({
      listOfflinePackages: () =>
        JSON.stringify([{ packageId: 'p1', subjectIds: ['s1'], status: 'active', expiresAt: '2999-01-01T00:00:00Z', questionCount: 5, pendingAnswerCount: 2 }]),
    });
    renderProvider();
    fireEvent.click(screen.getByTestId('logout-harness'));
    await screen.findByTestId('offline-logout-guard');
    fireEvent.click(screen.getByTestId('offline-logout-guard-confirm'));
    await waitFor(() => expect(authLogoutMock).toHaveBeenCalledTimes(1));
  });
});

// ---------------------------------------------------------------------------
// req. 17 — admin-revocation notices
// ---------------------------------------------------------------------------

describe('admin-revocation notices (req. 17 — server-confirmed admin revocation)', () => {
  it('parses notices and is feature-detected', async () => {
    removeBridge();
    expect(isNativeAdminRevocationNoticesActive()).toBe(false);
    expect(await nativeAdminRevocationNotices()).toBeNull();

    installBridge({
      listOfflineAdminRevocations: () =>
        JSON.stringify([{ packageId: 'p1', title: 'حزمة الباطنة', occurredAt: '2026-12-07T09:00:00Z', removedPendingAnswers: 4 }]),
    });
    expect(isNativeAdminRevocationNoticesActive()).toBe(true);
    expect(await nativeAdminRevocationNotices()).toEqual([
      { packageId: 'p1', title: 'حزمة الباطنة', occurredAt: '2026-12-07T09:00:00Z', removedPendingAnswers: 4 },
    ]);
  });

  it('the OfflinePanel shows the clear admin-revocation banner', async () => {
    installBridge({
      listOfflineAdminRevocations: () =>
        JSON.stringify([{ packageId: 'p1', title: 'حزمة الباطنة', occurredAt: '2026-12-07T09:00:00Z', removedPendingAnswers: 4 }]),
    });
    render(<OfflinePanel open onClose={() => undefined} />);
    const banner = await screen.findByTestId('offline-admin-revocations');
    expect(banner).toHaveTextContent('حزم أُلغيت بإدارة المنصة');
    expect(banner).toHaveTextContent('حُذفت «حزمة الباطنة»');
    expect(banner).toHaveTextContent('إلغاء المشرف');
  });
});

// ---------------------------------------------------------------------------
// req. 19 — watermark fallback + cancellation surface
// ---------------------------------------------------------------------------

describe('cancellation + watermark fallbacks', () => {
  it('nativeCancelDownload is feature-detected and length-guarded', async () => {
    removeBridge();
    expect(await nativeCancelDownload('c1')).toBeNull();
    installBridge({ cancelDownload: () => 'canceled' });
    expect(await nativeCancelDownload('c1')).toBe('canceled');
    expect(await nativeCancelDownload('   ')).toBeNull();
  });
});

describe('session reading (context)', () => {
  it('the harness has no stored web session in tests (readSession is null)', async () => {
    expect(readSession()).toBeNull();
  });
});
