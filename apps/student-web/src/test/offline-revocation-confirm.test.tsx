import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';

const { subjectsGetMock } = vi.hoisted(() => ({ subjectsGetMock: vi.fn() }));
vi.mock('@/services/api-client', () => ({
  apiClient: { get: subjectsGetMock, post: vi.fn(), put: vi.fn(), delete: vi.fn(), patch: vi.fn() },
}));

/**
 * W2 (revocation-confirm, Owner decision B) — regression suite.
 *
 * "If revoked content has unsent local answers, clearly warn the student that
 * those answers will be deleted. Delete them only after the student explicitly
 * confirms. Do not silently delete them. Do not treat dismissal, timeout, app
 * closure, backgrounding, network interruption, or process death as
 * confirmation. If no pending answers exist, do not show a misleading
 * destructive warning."
 *
 * Locks:
 *  1. Packages wrapper (native-packages.ts): 'confirm_required' surfaces
 *     VERBATIM from the plain remove (never swallowed into a generic error);
 *     the optional removeOfflinePackageConfirmed bridge method is
 *     feature-detected per call with an honest plain-remove fallback for
 *     pre-W2 shells; the surface stays ACTIVE on a bridge that predates the
 *     confirmed method.
 *  2. OfflinePanel packages tab: a row with pendingAnswerCount > 0 opens the
 *     destructive CenteredDialog on trash click — NO bridge removal happens
 *     yet; cancel / backdrop / Escape close the dialog without any removal
 *     call; only the explicit «حذف نهائي» press calls the confirmed removal
 *     and refreshes the list; a revoked row's dialog also says the package
 *     was revoked; a row with 0/null pending keeps the direct removal (no
 *     misleading destructive warning).
 *  3. The confirm dialog is plain React state — no timers, no
 *     unmount/background listeners (asserted structurally by the dismissal
 *     tests: dismissal never mutates anything).
 */

type MutableGlobal = Record<string, unknown>;

function installFullBridge(overrides: Record<string, unknown> = {}): void {
  (globalThis as unknown as MutableGlobal).CmsNative = {
    hasNativeShell: () => true,
    getPlatform: () => 'android',
    getAppVersion: () => '0.5.0',
    getInstallationId: () => '11111111-2222-4333-8444-555555555555',
    // Batch-4 media cache + Night Task 3 catalog (the panel reads both tabs).
    listCached: () => '[]',
    ensureLocal: () => 'ready',
    openLocal: () => 'opened',
    cacheStatus: () => 'ready',
    removeCached: () => 'removed',
    // Wave 2 packages contract + the W2 revocation-confirm addition.
    listOfflinePackages: () => '[]',
    downloadOfflinePackage: () => 'started',
    offlinePackageStatus: () => 'absent',
    removeOfflinePackage: () => 'removed',
    removeOfflinePackageConfirmed: () => 'removed',
    openOfflineExam: () => 'opened',
    // Wave 5 courses contract (the panel reads the tab on mount).
    listOfflineCourseEpisodes: () => '[]',
    ensureCourseEpisodeLocal: () => 'started',
    courseEpisodeStatus: () => 'absent',
    removeOfflineCourseEpisode: () => 'removed',
    openOfflineCourseEpisode: () => 'opened',
    ...overrides,
  };
}

/** A pre-W2 shell: the five CORE package methods, no confirmed remove. */
function installPreW2PackagesBridge(overrides: Record<string, unknown> = {}): void {
  installFullBridge({ removeOfflinePackageConfirmed: undefined, ...overrides });
}

function removeBridge(): void {
  delete (globalThis as unknown as MutableGlobal).CmsNative;
}

const PACKAGE_ID = 'pkg-11111111-2222-4333-8444-555555555555';

// ---- sonner toast spy (the panel surfaces honest removal failures) ----
const { toastErrorMock } = vi.hoisted(() => ({ toastErrorMock: vi.fn() }));
vi.mock('sonner', () => ({
  toast: { message: vi.fn(), error: toastErrorMock, success: vi.fn(), info: vi.fn(), warning: vi.fn() },
}));

beforeEach(() => {
  removeBridge();
  vi.clearAllMocks();
  subjectsGetMock.mockResolvedValue({ data: { items: [] } });
  window.sessionStorage.clear();
  window.localStorage.clear();
});

afterEach(() => {
  removeBridge();
  window.sessionStorage.clear();
  window.localStorage.clear();
  vi.restoreAllMocks();
});

// ---------------------------------------------------------------------
// 1) packages wrapper — confirm_required surfaces; confirmed remove; compat
// ---------------------------------------------------------------------
describe('offline packages wrapper (native-packages.ts) — W2 revocation-confirm', () => {
  it("surfaces the native 'confirm_required' code verbatim — never a generic error", async () => {
    installFullBridge({ removeOfflinePackage: () => 'confirm_required' });
    const { nativeRemoveOfflinePackage } = await import('@/utils/native-packages');
    expect(await nativeRemoveOfflinePackage(PACKAGE_ID)).toBe('confirm_required');
  });

  it('calls removeOfflinePackageConfirmed with the trimmed id and returns its code', async () => {
    const confirmedSpy = vi.fn(() => 'removed');
    const plainSpy = vi.fn(() => 'confirm_required');
    installFullBridge({ removeOfflinePackageConfirmed: confirmedSpy, removeOfflinePackage: plainSpy });
    const { nativeRemoveOfflinePackageConfirmed } = await import('@/utils/native-packages');
    expect(await nativeRemoveOfflinePackageConfirmed(`  ${PACKAGE_ID}  `)).toBe('removed');
    expect(confirmedSpy).toHaveBeenCalledWith(PACKAGE_ID);
    expect(plainSpy).not.toHaveBeenCalled();
  });

  it('falls back to the plain remove on a pre-W2 shell (method absent, surface still active)', async () => {
    installPreW2PackagesBridge({ removeOfflinePackage: () => 'removed' });
    const {
      isNativePackagesSurfaceActive,
      nativeRemoveOfflinePackageConfirmed,
    } = await import('@/utils/native-packages');
    // The five core methods are intact: the surface stays active for the panel.
    expect(isNativePackagesSurfaceActive()).toBe(true);
    expect(await nativeRemoveOfflinePackageConfirmed(PACKAGE_ID)).toBe('removed');
  });

  it('maps a null/throwing confirmed call to null (never propagates)', async () => {
    installFullBridge({
      removeOfflinePackageConfirmed: () => { throw new Error('boom'); },
      removeOfflinePackage: () => 'confirm_required',
    });
    const { nativeRemoveOfflinePackageConfirmed } = await import('@/utils/native-packages');
    expect(await nativeRemoveOfflinePackageConfirmed(PACKAGE_ID)).toBeNull();
  });

  it('carries Arabic deny messages for the new confirm_required and revoked codes', async () => {
    const { nativePackageDenyMessage } = await import('@/utils/native-packages');
    expect(nativePackageDenyMessage('confirm_required')).toBe(
      'هذه الحزمة تحتوي إجابات بانتظار المزامنة — أكّد حذفها مع الإجابات من نافذة التأكيد.',
    );
    expect(nativePackageDenyMessage('revoked')).toBe('هذه الحزمة ملغاة ولا يمكن استخدامها دون اتصال.');
  });
});

// ---------------------------------------------------------------------
// 2) OfflinePanel packages tab — the destructive confirm dialog
// ---------------------------------------------------------------------
import { OfflinePanel } from '@/features/offline/OfflinePanel';

function packageRow(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    packageId: PACKAGE_ID,
    subjectIds: ['sub-1'],
    title: 'حزمة القلب',
    status: 'active',
    expiresAt: '2027-01-01T00:00:00Z',
    questionCount: 40,
    pendingAnswerCount: 3,
    ...overrides,
  };
}

function renderPanel(): void {
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <OfflinePanel open onClose={() => undefined} />
    </QueryClientProvider>,
  );
}

async function openPackagesTabWithRows(rows: Array<Record<string, unknown>>): Promise<void> {
  renderPanel();
  fireEvent.click(screen.getByTestId('offline-panel-tab-packages'));
  await screen.findByTestId(`offline-package-${PACKAGE_ID}`);
  expect(rows.length).toBeGreaterThan(0);
}

describe('OfflinePanel packages tab — W2 revocation-confirm dialog', () => {
  it('a row with pending answers opens the destructive dialog on trash click — no bridge removal yet', async () => {
    const removeSpy = vi.fn(() => 'removed');
    const confirmedSpy = vi.fn(() => 'removed');
    const list = [packageRow()];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    // The dialog is the ONLY thing that happened — nothing was deleted.
    expect(screen.getByTestId('offline-package-remove-confirm')).toBeInTheDocument();
    expect(screen.getByText('حذف الحزمة والإجابات؟')).toBeInTheDocument();
    expect(screen.getByText(/إجابات غير مُزامَنة/)).toBeInTheDocument();
    expect(screen.getByText(/لا يمكن التراجع/)).toBeInTheDocument();
    expect(within(screen.getByTestId('offline-package-remove-confirm')).getByText(/3/)).toBeInTheDocument();
    expect(removeSpy).not.toHaveBeenCalled();
    expect(confirmedSpy).not.toHaveBeenCalled();
  });

  it('cancel closes the dialog and deletes nothing — no removal call, no success claim', async () => {
    const removeSpy = vi.fn(() => 'removed');
    const confirmedSpy = vi.fn(() => 'removed');
    const list = [packageRow()];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    fireEvent.click(screen.getByTestId('offline-package-remove-confirm-cancel'));
    expect(screen.queryByTestId('offline-package-remove-confirm')).not.toBeInTheDocument();
    expect(removeSpy).not.toHaveBeenCalled();
    expect(confirmedSpy).not.toHaveBeenCalled();
    expect(toastErrorMock).not.toHaveBeenCalled();
    // The row is still there — the list was never emptied.
    expect(screen.getByTestId(`offline-package-${PACKAGE_ID}`)).toBeInTheDocument();
  });

  it('Escape dismisses the dialog without deleting (dismissal is never confirmation)', async () => {
    const removeSpy = vi.fn(() => 'removed');
    const confirmedSpy = vi.fn(() => 'removed');
    const list = [packageRow()];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    expect(screen.getByTestId('offline-package-remove-confirm')).toBeInTheDocument();
    fireEvent.keyDown(window, { key: 'Escape' });
    expect(screen.queryByTestId('offline-package-remove-confirm')).not.toBeInTheDocument();
    expect(removeSpy).not.toHaveBeenCalled();
    expect(confirmedSpy).not.toHaveBeenCalled();
    expect(screen.getByTestId(`offline-package-${PACKAGE_ID}`)).toBeInTheDocument();
  });

  it('a backdrop pointer-down dismisses the dialog without deleting', async () => {
    const removeSpy = vi.fn(() => 'removed');
    const confirmedSpy = vi.fn(() => 'removed');
    const list = [packageRow()];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    expect(screen.getByTestId('offline-package-remove-confirm')).toBeInTheDocument();
    // Radix attaches its outside-pointerdown listener on a setTimeout(0) —
    // let that macrotask settle before simulating the backdrop press.
    await new Promise((resolve) => { setTimeout(resolve, 0); });
    const overlay = document.querySelector('.dialog-overlay') as HTMLElement | null;
    expect(overlay).not.toBeNull();
    if (overlay) {
      fireEvent.pointerDown(overlay);
      fireEvent.click(overlay);
    }
    expect(screen.queryByTestId('offline-package-remove-confirm')).not.toBeInTheDocument();
    expect(removeSpy).not.toHaveBeenCalled();
    expect(confirmedSpy).not.toHaveBeenCalled();
  });

  it('the explicit «حذف نهائي» confirm calls the confirmed removal with the id and refreshes', async () => {
    const removeSpy = vi.fn(() => 'confirm_required');
    const confirmedSpy = vi.fn(() => 'removed');
    let list = [packageRow()];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    fireEvent.click(screen.getByTestId('offline-package-remove-confirm-delete'));
    expect(confirmedSpy).toHaveBeenCalledWith(PACKAGE_ID);
    expect(removeSpy).not.toHaveBeenCalled(); // the direct remove is never the deletion path here
    list = [];
    await waitFor(() => expect(screen.getByTestId('offline-packages-empty')).toBeInTheDocument());
  });

  it('a failed confirmed removal surfaces the honest error and never claims success', async () => {
    const confirmedSpy = vi.fn(() => 'denied_native_session');
    const list = [packageRow()];
    installFullBridge({
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    fireEvent.click(screen.getByTestId('offline-package-remove-confirm-delete'));
    expect(confirmedSpy).toHaveBeenCalledWith(PACKAGE_ID);
    await waitFor(() =>
      expect(toastErrorMock).toHaveBeenCalledWith('لتخزين الحزم دون اتصال سجّل الدخول أولاً ثم أعد المحاولة.'),
    );
    // The list re-reads the truthful state: the row is still there.
    expect(await screen.findByTestId(`offline-package-${PACKAGE_ID}`)).toBeInTheDocument();
  });

  it('a revoked row with pending answers opens the same dialog and names the revocation', async () => {
    const removeSpy = vi.fn(() => 'confirm_required');
    const confirmedSpy = vi.fn(() => 'removed');
    const list = [packageRow({ status: 'revoked' })];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    renderPanel();
    fireEvent.click(screen.getByTestId('offline-panel-tab-packages'));
    await screen.findByTestId(`offline-package-${PACKAGE_ID}`);
    expect(screen.getByTestId(`offline-package-status-${PACKAGE_ID}`)).toHaveTextContent('ملغاة');

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    expect(screen.getByTestId('offline-package-remove-confirm')).toBeInTheDocument();
    expect(screen.getByTestId('offline-package-remove-confirm-revoked')).toHaveTextContent('هذه الحزمة مُلغاة');
    expect(removeSpy).not.toHaveBeenCalled();

    // The confirm path is the same for revoked rows.
    fireEvent.click(screen.getByTestId('offline-package-remove-confirm-delete'));
    expect(confirmedSpy).toHaveBeenCalledWith(PACKAGE_ID);
  });

  it('a row with zero pending answers removes directly — no misleading destructive warning', async () => {
    const removeSpy = vi.fn(() => 'removed');
    const confirmedSpy = vi.fn(() => 'removed');
    let list = [packageRow({ pendingAnswerCount: 0 })];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      removeOfflinePackageConfirmed: confirmedSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    expect(screen.queryByTestId('offline-package-remove-confirm')).not.toBeInTheDocument();
    expect(removeSpy).toHaveBeenCalledWith(PACKAGE_ID);
    expect(confirmedSpy).not.toHaveBeenCalled();
    list = [];
    await waitFor(() => expect(screen.getByTestId('offline-packages-empty')).toBeInTheDocument());
  });

  it('a row with no pendingAnswerCount at all also removes directly (older bridge rows)', async () => {
    const removeSpy = vi.fn(() => 'removed');
    const list = [packageRow({ pendingAnswerCount: undefined })];
    installFullBridge({
      removeOfflinePackage: removeSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    expect(screen.queryByTestId('offline-package-remove-confirm')).not.toBeInTheDocument();
    expect(removeSpy).toHaveBeenCalledWith(PACKAGE_ID);
  });

  it('a pre-W2 shell confirm falls back to the plain remove (the student just confirmed)', async () => {
    const plainSpy = vi.fn(() => 'removed');
    let list = [packageRow()];
    installPreW2PackagesBridge({
      removeOfflinePackage: plainSpy,
      listOfflinePackages: () => JSON.stringify(list),
    });
    await openPackagesTabWithRows(list);

    fireEvent.click(screen.getByTestId(`offline-package-remove-${PACKAGE_ID}`));
    expect(screen.getByTestId('offline-package-remove-confirm')).toBeInTheDocument();
    fireEvent.click(screen.getByTestId('offline-package-remove-confirm-delete'));
    expect(plainSpy).toHaveBeenCalledWith(PACKAGE_ID);
    list = [];
    await waitFor(() => expect(screen.getByTestId('offline-packages-empty')).toBeInTheDocument());
  });
});
