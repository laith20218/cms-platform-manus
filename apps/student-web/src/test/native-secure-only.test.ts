import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  nativeAdminRevocationNotices,
  nativeDownloadOfflinePackage,
  nativeDownloadOfflinePracticePackage,
  nativeListOfflinePackages,
  nativeOfflinePackageRequestStatus,
  nativeRemoveOfflinePackageConfirmed,
  isNativePackagesSurfaceActive,
} from '@/utils/native-packages';
import {
  nativeCancelDownload,
  nativeEnsureLocal,
  nativeListCached,
  nativeOpenLocal,
  nativeRemoveCached,
  nativeStorageSummary,
  isNativeCatalogActive,
  isNativeMediaCacheActive,
  isNativeStorageSummaryActive,
} from '@/utils/native-cache';
import {
  isNativeCoursesSurfaceActive,
  nativeEnsureCourseEpisodeLocal,
  nativeListOfflineCourseEpisodes,
  nativeOpenOfflineCourseEpisode,
} from '@/utils/native-courses';
import {
  nativeNotifyWebSessionEndedAsync,
  nativePublishStudentIdentityAsync,
  sealForLocalPersistenceAsync,
  unsealForLocalPersistenceAsync,
} from '@/utils/native-bridge';
import { installSecureNativeFixture } from './secure-native-fixture';

type MutableGlobal = Record<string, unknown>;

const legacy = {
  hasNativeShell: vi.fn(() => true),
  getPlatform: vi.fn(() => 'android'),
  getAppVersion: vi.fn(() => 'old'),
  getInstallationId: vi.fn(() => 'legacy-id'),
  listOfflinePackages: vi.fn(() => '[]'),
  downloadOfflinePackage: vi.fn(() => 'started'),
  offlinePackageStatus: vi.fn(() => 'ready'),
  removeOfflinePackage: vi.fn(() => 'removed'),
  removeOfflinePackageConfirmed: vi.fn(() => 'removed'),
  openOfflineExam: vi.fn(() => 'opened'),
  offlinePackageRequestStatus: vi.fn(() => 'ready'),
  listOfflineAdminRevocations: vi.fn(() => '[]'),
  ensureLocal: vi.fn(() => 'ready'),
  openLocal: vi.fn(() => 'opened'),
  cacheStatus: vi.fn(() => 'ready'),
  cancelDownload: vi.fn(() => 'canceled'),
  listCached: vi.fn(() => '[]'),
  removeCached: vi.fn(() => 'removed'),
  getOfflineStorageSummary: vi.fn(() => '{"mediaBytes":1,"episodeBytes":2,"packageBytes":3,"capBytes":4}'),
  listOfflineCourseEpisodes: vi.fn(() => '[]'),
  ensureCourseEpisodeLocal: vi.fn(() => 'started'),
  courseEpisodeStatus: vi.fn(() => 'ready'),
  removeOfflineCourseEpisode: vi.fn(() => 'removed'),
  openOfflineCourseEpisode: vi.fn(() => 'opened'),
  sealForLocalPersistence: vi.fn(() => 'v1:sealed'),
  unsealForLocalPersistence: vi.fn(() => 'plain'),
  notifyWebSessionEnded: vi.fn(() => 'wiped'),
  publishStudentIdentity: vi.fn(() => 'published'),
};

afterEach(() => {
  delete (globalThis as unknown as MutableGlobal).CmsNative;
  delete (globalThis as unknown as MutableGlobal).cmsNativeSecure;
  vi.clearAllMocks();
});

describe('migrated native capabilities require cmsNativeSecure', () => {
  it('sends training downloads only through packages.downloadPractice and rejects exam scopes', async () => {
    let requestJson = '';
    const practiceHandler = vi.fn((args: Record<string, unknown>) => {
      requestJson = String(args.requestJson ?? '');
      return 'queued';
    });
    installSecureNativeFixture({ 'packages.downloadPractice': practiceHandler });

    await expect(nativeDownloadOfflinePracticePackage({
      subjectId: '11111111-2222-4333-8444-555555555555',
      title: 'أمراض القلب',
      accessToken: 'session-token',
    })).resolves.toBe('queued');
    expect(practiceHandler).toHaveBeenCalledTimes(1);
    expect(JSON.parse(requestJson)).toEqual({
      subjectId: '11111111-2222-4333-8444-555555555555',
      practice: true,
      accessToken: 'session-token',
      title: 'أمراض القلب',
    });
    await expect(nativeDownloadOfflinePracticePackage({
      subjectId: '11111111-2222-4333-8444-555555555555',
      examId: '22222222-2222-4333-8444-555555555555',
    })).resolves.toBeNull();
    expect(practiceHandler).toHaveBeenCalledTimes(1);
  });

  it('keeps offline panels unsupported and never invokes legacy package, media, or course methods', async () => {
    (globalThis as unknown as MutableGlobal).CmsNative = legacy;

    expect(isNativePackagesSurfaceActive()).toBe(false);
    expect(isNativeMediaCacheActive()).toBe(false);
    expect(isNativeCatalogActive()).toBe(false);
    expect(isNativeStorageSummaryActive()).toBe(false);
    expect(isNativeCoursesSurfaceActive()).toBe(false);

    expect(await nativeListOfflinePackages()).toBeNull();
    expect(await nativeDownloadOfflinePackage({ subjectId: 'subject' })).toBeNull();
    expect(await nativeOfflinePackageRequestStatus({ subjectId: 'subject' })).toBe('unsupported');
    expect(await nativeRemoveOfflinePackageConfirmed('package')).toBeNull();
    expect(await nativeAdminRevocationNotices()).toBeNull();
    expect(await nativeEnsureLocal('content', 'pdf')).toBeNull();
    expect(await nativeOpenLocal('content')).toBeNull();
    expect(await nativeCancelDownload('content')).toBeNull();
    expect(await nativeListCached()).toBeNull();
    expect(await nativeRemoveCached('content')).toBeNull();
    expect(await nativeStorageSummary()).toBeNull();
    expect(await nativeListOfflineCourseEpisodes()).toBeNull();
    expect(await nativeEnsureCourseEpisodeLocal({ episodeId: 'episode' })).toBeNull();
    expect(await nativeOpenOfflineCourseEpisode('episode')).toBeNull();

    for (const method of Object.values(legacy)) expect(method).not.toHaveBeenCalled();
  });

  it('keeps async seal, session-ended, and identity helpers fail-closed without the secure channel', async () => {
    (globalThis as unknown as MutableGlobal).CmsNative = legacy;
    expect(await sealForLocalPersistenceAsync('plain')).toBeNull();
    expect(await unsealForLocalPersistenceAsync('v1:sealed')).toBeNull();
    expect(await nativeNotifyWebSessionEndedAsync()).toBeNull();
    expect(await nativePublishStudentIdentityAsync({ fullName: 'طالب' })).toBe(false);
    expect(legacy.sealForLocalPersistence).not.toHaveBeenCalled();
    expect(legacy.unsealForLocalPersistence).not.toHaveBeenCalled();
    expect(legacy.notifyWebSessionEnded).not.toHaveBeenCalled();
    expect(legacy.publishStudentIdentity).not.toHaveBeenCalled();
  });
});
