import { installSecureNativeFixture } from './secure-native-fixture';

type LegacyStub = Record<string, unknown>;
type Handler = (args: Record<string, unknown>) => string | Error;

/**
 * Test adapter only: lets older suites keep concise method-shaped stub overrides
 * while exercising the production secure JSON request/reply transport. It never
 * installs or invokes window.CmsNative.
 */
export function installSecureNativeLegacyAdapter(legacy: LegacyStub): void {
  const method = (name: string): ((...args: unknown[]) => unknown) | null =>
    typeof legacy[name] === 'function' ? legacy[name] as (...args: unknown[]) => unknown : null;
  const invoke = (name: string, args: unknown[] = [], fallback = 'absent'): string => {
    const fn = method(name);
    if (!fn) return fallback;
    const value = fn(...args);
    return typeof value === 'string' ? value : fallback;
  };
  const arg = (args: Record<string, unknown>, key: string) => args[key];
  const handlers: Record<string, Handler> = {
    'shell.info': () => JSON.stringify({
      hasNativeShell: true,
      platform: invoke('getPlatform', [], 'android'),
      appVersion: invoke('getAppVersion', [], '0.0.0'),
      installationId: invoke('getInstallationId', [], 'test-installation'),
    }),
    'cache.list': () => invoke('listCached', [], '[]'),
    'cache.ensure': args => invoke('ensureLocal', [arg(args, 'contentId'), arg(args, 'type'), arg(args, 'hintsJson')], 'started'),
    'cache.open': args => invoke('openLocal', [arg(args, 'contentId')], 'opened'),
    'cache.status': args => invoke('cacheStatus', [arg(args, 'contentId')], 'absent'),
    'cache.cancel': args => invoke('cancelDownload', [arg(args, 'contentId')], 'unsupported'),
    'cache.remove': args => invoke('removeCached', [arg(args, 'contentId')], 'removed'),
    'cache.clear': () => invoke('clearCache', [], 'cleared'),
    'packages.list': () => invoke('listOfflinePackages', [], '[]'),
    'packages.download': args => invoke('downloadOfflinePackage', [typeof args.requestJson === 'string' ? args.requestJson : JSON.stringify(args)], 'started'),
    'packages.downloadPractice': args => {
      const requestJson = typeof args.requestJson === 'string' ? args.requestJson : JSON.stringify(args);
      return method('downloadOfflinePracticePackage')
        ? invoke('downloadOfflinePracticePackage', [requestJson], 'started')
        : invoke('downloadOfflinePackage', [requestJson], 'started');
    },
    'packages.status': args => invoke('offlinePackageStatus', [typeof args.requestJson === 'string' ? args.requestJson : JSON.stringify(args)], 'absent'),
    'packages.requestStatus': args => invoke('offlinePackageRequestStatus', [typeof args.requestJson === 'string' ? args.requestJson : JSON.stringify(args)], 'absent'),
    'packages.remove': args => invoke('removeOfflinePackage', [arg(args, 'packageId')], 'removed'),
    'packages.removeConfirmed': args => invoke('removeOfflinePackageConfirmed', [arg(args, 'packageId')], 'removed'),
    'packages.open': args => invoke('openOfflineExam', [arg(args, 'packageId')], 'opening'),
    'packages.revocations': () => invoke('listOfflineAdminRevocations', [], '[]'),
    'packages.storageSummary': () => method('getOfflineStorageSummary')
      ? invoke('getOfflineStorageSummary')
      : new Error('unsupported capability: packages.storageSummary'),
    'courses.list': () => invoke('listOfflineCourseEpisodes', [], '[]'),
    'courses.ensure': args => invoke('ensureCourseEpisodeLocal', [arg(args, 'episodeJson')], 'started'),
    'courses.status': args => invoke('courseEpisodeStatus', [arg(args, 'episodeId')], 'absent'),
    'courses.remove': args => invoke('removeOfflineCourseEpisode', [arg(args, 'episodeId')], 'removed'),
    'courses.open': args => invoke('openOfflineCourseEpisode', [arg(args, 'episodeId')], 'opening'),
  };
  installSecureNativeFixture(handlers);
}
