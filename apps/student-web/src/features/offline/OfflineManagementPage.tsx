import { useNavigate } from 'react-router-dom';
import { OfflinePanel } from './OfflinePanel';

/** Full-page entry point for offline content management. The panel portals to
 * document.body so the sticky, translucent application navbar cannot clip it. */
export default function OfflineManagementPage() {
  const navigate = useNavigate();
  return (
    <OfflinePanel
      open
      onClose={() => navigate('/dashboard', { replace: true })}
      onNavigateTo={(path) => navigate(path)}
    />
  );
}
