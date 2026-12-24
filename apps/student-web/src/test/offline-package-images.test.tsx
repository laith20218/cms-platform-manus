import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, within } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { installSecureNativeFixture, removeSecureNativeFixture } from './secure-native-fixture';

const { subjectsGetMock } = vi.hoisted(() => ({ subjectsGetMock: vi.fn() }));
vi.mock('@/services/api-client', () => ({
  apiClient: { get: subjectsGetMock, post: vi.fn(), put: vi.fn(), delete: vi.fn(), patch: vi.fn() },
}));

/**
 * W3 (incomplete images, Owner decision 3C) — the LISTING-level honesty suite.
 *
 * The exam player already surfaces the per-question count and the package
 * banner (offline-exam-2a.test.tsx); what this suite locks is everything
 * UPSTREAM of the open click:
 *  1. Wrapper (native-packages.ts): the optional `omittedImageCount` row field
 *     parses junk-tolerantly (a real count survives; absent/undefined and
 *     garbage become undefined — NEVER coerced to 0, because undefined means
 *     "unknown" and 0 means "parsed and fully successful"; conflating them
 *     would let a legacy row read as complete).
 *  2. OfflinePanel packages tab: a row whose aggregate is > 0 carries the
 *     Arabic warning chip («صور ناقصة: N», testid offline-package-omitted-images-<id>)
 *     styled as WARNING, never danger — the package stays openable (the rest
 *     of it downloaded), but it must never read as content-complete.
 */

function installFullBridge(overrides: Record<string, unknown> = {}): void {
  const responder = (name: string, args: Record<string, unknown>, fallback: string) => {
    const candidate = overrides[name];
    return typeof candidate === 'function' ? (candidate as (arg: unknown) => string)(args.packageId) : fallback;
  };
  installSecureNativeFixture({
    'packages.list': args => responder('listOfflinePackages', args, '[]'),
    'packages.download': args => responder('downloadOfflinePackage', args, 'started'),
    'packages.status': args => responder('offlinePackageStatus', args, 'absent'),
    'packages.remove': args => responder('removeOfflinePackage', args, 'removed'),
    'packages.open': args => responder('openOfflineExam', args, 'opened'),
  });
}

function removeBridge(): void {
  removeSecureNativeFixture();
}

const COMPLETE_PACKAGE_ID = 'pkg-11111111-2222-4333-8444-555555555555';
const INCOMPLETE_PACKAGE_ID = 'pkg-66666666-7777-4888-8999-000000000000';

/** One valid W3 row shape with the given omittedImageCount treatment. */
function packageRow(packageId: string, extra: Record<string, unknown>): Record<string, unknown> {
  return {
    packageId,
    subjectIds: ['sub-1'],
    title: 'حزمة القلب',
    status: 'active',
    expiresAt: '2027-01-01T00:00:00Z',
    questionCount: 40,
    pendingAnswerCount: 0,
    ...extra,
  };
}

beforeEach(() => {
  removeBridge();
  vi.clearAllMocks();
  subjectsGetMock.mockResolvedValue({ data: { items: [] } });
});

afterEach(() => {
  removeBridge();
});

// ---------------------------------------------------------------------
// 1) wrapper — the optional omittedImageCount row field
// ---------------------------------------------------------------------
describe('offline packages wrapper — omittedImageCount (W3)', () => {
  it('keeps a real counted aggregate on the parsed row', async () => {
    installFullBridge({
      listOfflinePackages: () => JSON.stringify([packageRow(INCOMPLETE_PACKAGE_ID, { omittedImageCount: 3 })]),
    });
    const { nativeListOfflinePackages } = await import('@/utils/native-packages');
    const rows = await nativeListOfflinePackages();
    expect(rows).not.toBeNull();
    expect(rows![0]).toMatchObject({ packageId: INCOMPLETE_PACKAGE_ID, omittedImageCount: 3 });
  });

  it('parses an explicit honest 0 (a fully successful package is not "unknown")', async () => {
    installFullBridge({
      listOfflinePackages: () => JSON.stringify([packageRow(COMPLETE_PACKAGE_ID, { omittedImageCount: 0 })]),
    });
    const { nativeListOfflinePackages } = await import('@/utils/native-packages');
    expect((await nativeListOfflinePackages())![0]).toMatchObject({ omittedImageCount: 0 });
  });

  it('leaves the field undefined when the native row omits it (legacy/not-yet-parsed record)', async () => {
    installFullBridge({
      listOfflinePackages: () => JSON.stringify([packageRow(COMPLETE_PACKAGE_ID, {})]),
    });
    const { nativeListOfflinePackages } = await import('@/utils/native-packages');
    const rows = await nativeListOfflinePackages();
    expect(rows).not.toBeNull();
    expect(rows![0].omittedImageCount).toBeUndefined();
  });

  it('is junk-tolerant: garbage counts degrade to undefined, never to 0 or NaN', async () => {
    installFullBridge({
      listOfflinePackages: () =>
        JSON.stringify([
          packageRow('pkg-junk-1', { omittedImageCount: 'many' }),
          packageRow('pkg-junk-2', { omittedImageCount: -2 }),
          packageRow('pkg-junk-3', { omittedImageCount: null }),
          packageRow('pkg-junk-4', { omittedImageCount: Number.POSITIVE_INFINITY }),
        ]),
    });
    const { nativeListOfflinePackages } = await import('@/utils/native-packages');
    const rows = await nativeListOfflinePackages();
    expect(rows).not.toBeNull();
    expect(rows).toHaveLength(4);
    for (const row of rows!) {
      expect(row.omittedImageCount).toBeUndefined();
    }
  });

  it('follows the existing count convention: a fractional count floors (display-only field)', async () => {
    installFullBridge({
      listOfflinePackages: () => JSON.stringify([packageRow('pkg-floor-1', { omittedImageCount: 2.5 })]),
    });
    const { nativeListOfflinePackages } = await import('@/utils/native-packages');
    expect((await nativeListOfflinePackages())![0].omittedImageCount).toBe(2);
  });
});

// ---------------------------------------------------------------------
// 2) OfflinePanel packages tab — the honest incompleteness chip
// ---------------------------------------------------------------------
import { OfflinePanel } from '@/features/offline/OfflinePanel';

function renderPanel(): void {
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <OfflinePanel open onClose={() => undefined} />
    </QueryClientProvider>,
  );
}

async function openPackagesTab(): Promise<void> {
  fireEvent.click(screen.getByTestId('offline-panel-tab-packages'));
  // The refresh sweep runs on a microtask timer — await the first row.
  await screen.findByTestId('offline-packages-list');
}

describe('OfflinePanel packages tab — omitted-images chip (W3)', () => {
  it('renders the warning chip with the exact Arabic count when omittedImageCount > 0', async () => {
    installFullBridge({
      listOfflinePackages: () => JSON.stringify([packageRow(INCOMPLETE_PACKAGE_ID, { omittedImageCount: 7 })]),
    });
    renderPanel();
    await openPackagesTab();
    const chip = screen.getByTestId(`offline-package-omitted-images-${INCOMPLETE_PACKAGE_ID}`);
    expect(chip).toHaveTextContent('صور ناقصة: 7');
    // Warning severity, never danger: the package still downloaded and opens.
    expect(chip.className).toContain('c-warning');
    expect(chip.className).not.toContain('c-danger');
    expect(chip).toHaveAttribute('role', 'note');
  });

  it('renders NO chip for an explicit 0 (fully successful) and an unknown (omitted) aggregate', async () => {
    installFullBridge({
      listOfflinePackages: () =>
        JSON.stringify([
          packageRow(COMPLETE_PACKAGE_ID, { omittedImageCount: 0 }),
          packageRow(INCOMPLETE_PACKAGE_ID, {}), // field absent — legacy/not-yet-parsed
        ]),
    });
    renderPanel();
    await openPackagesTab();
    expect(screen.queryByTestId(`offline-package-omitted-images-${COMPLETE_PACKAGE_ID}`)).not.toBeInTheDocument();
    expect(screen.queryByTestId(`offline-package-omitted-images-${INCOMPLETE_PACKAGE_ID}`)).not.toBeInTheDocument();
  });

  it('renders NO chip when the native count is garbage (junk degrades to undefined, no fake count)', async () => {
    installFullBridge({
      listOfflinePackages: () => JSON.stringify([packageRow(INCOMPLETE_PACKAGE_ID, { omittedImageCount: 'lots' })]),
    });
    renderPanel();
    await openPackagesTab();
    expect(screen.getByTestId(`offline-package-${INCOMPLETE_PACKAGE_ID}`)).toBeInTheDocument();
    expect(screen.queryByTestId(`offline-package-omitted-images-${INCOMPLETE_PACKAGE_ID}`)).not.toBeInTheDocument();
  });

  it('never blocks opening an incomplete package — the row keeps its open action', async () => {
    const openSpy = vi.fn(() => 'opening');
    installFullBridge({
      openOfflineExam: openSpy,
      listOfflinePackages: () => JSON.stringify([packageRow(INCOMPLETE_PACKAGE_ID, { omittedImageCount: 2 })]),
    });
    renderPanel();
    await openPackagesTab();
    const row = screen.getByTestId(`offline-package-${INCOMPLETE_PACKAGE_ID}`);
    expect(within(row).getByTestId(`offline-package-omitted-images-${INCOMPLETE_PACKAGE_ID}`)).toBeInTheDocument();
    // The open button is still there and still fires — honest warning, no blocking.
    fireEvent.click(screen.getByTestId(`offline-package-open-${INCOMPLETE_PACKAGE_ID}`));
    expect(openSpy).toHaveBeenCalledWith(INCOMPLETE_PACKAGE_ID);
  });
});
