import { useAuth } from '@/app/providers/useAuth';
import { useContentProtection } from '@/features/security/useContentProtection';

/**
 * Security wrapper component - applies content protection to protected pages.
 * Usage: <SecurityWrapper><ProtectedContent /></SecurityWrapper>
 */
export function SecurityWrapper({ children }: { children: React.ReactNode }) {
  const { user } = useAuth();

  useContentProtection({
    studentName: user?.fullName || '',
    // Offline follow-up (req. 19): the watermark identity is the student NUMBER —
    // «غير متوفر» when unset — never the phone number.
    studentIdentity: user?.studentNumber || 'غير متوفر',
    antiCopy: true,
    devToolsDetection: true,
    watermark: true,
    screenshotDetection: false,
  });

  return <>{children}</>;
}
