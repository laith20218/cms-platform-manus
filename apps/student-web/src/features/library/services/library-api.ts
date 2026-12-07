import { apiClient } from '@/services/api-client';
import { entitlementRequestConfig } from '@/features/entitlements/services/entitlement-api';
import type { PdfAnnotation, SaveAnnotationsBatch, SaveAnnotationsResult } from '@/features/media-player/pdf/pdf-types';

/** Wire row of a server-persisted page bookmark (Wave 12.5.B). */
export interface FileBookmarkDto {
  id: string;
  pageNumber: number;
  snippet?: string | null;
  createdAt: string;
  updatedAt: string;
}

interface PagedLibraryFiles {
  items: LibraryFile[];
  total: number;
  page: number;
  pageSize: number;
  totalPages: number;
}

export interface LibraryFile {
  id: string;
  /** API class enum name, PascalCase: Pdf | Html | Image | Video | Audio | Summary | Comprehensive | Paragraph. */
  type: string;
  title: string;
  description?: string;
  fileSize: number;
  durationSeconds?: number;
  pagesCount?: number;
  thumbnailUrl?: string;
  viewsCount: number;
  isFavorite: boolean;
  /** Curricular category (Curriculum / Lecture / Summary / GoldenIdeas) — null = uncategorized. */
  category?: string | null;
  createdAt?: string | null;
  /** W20.3 — the six-digit public code (additive server key; always shown next
   * to the title, searchable by name OR code). Absent on legacy payloads. */
  publicCode?: string | null;
}

/** Full file detail (GET /library/{id}) — carries the physical MIME (fileFormat). */
export interface LibraryFileDetail extends LibraryFile {
  subjectId: string;
  lectureId?: string | null;
  /** The stored content type, e.g. "application/pdf" — null on legacy rows. */
  fileFormat?: string | null;
  youtubeVideoId?: string | null;
  tags?: string[];
  favoritesCount?: number;
  /** Wave 11.9 — Ghostscript font pipeline flag (additive server key): true ONLY
   * when the server re-embedded the PDF's fonts ({key}-fixed object). Absent on
   * legacy API responses → the player keeps R19 path rendering (safe default). */
  fontPipelineFixed?: boolean;
  /** Wave 13 (F3) — trusted interactive-lesson flag (additive server key, text/html
   * rows only). Absent on legacy API responses → static rendering, safe default. */
  enableScripts?: boolean;
}

export interface FileAccess {
  accessUrl: string;
  expiresAt: string;
  watermark: {
    studentName: string;
    studentPhone: string;
    timestamp: string;
    siteName: string;
    /** Offline follow-up (req. 19): the rendered watermark is name + student number — never the phone. */
    studentNumber?: string | null;
  };
}

/** R51 — grant from POST /library/{id}/html-access (single-use, 5-minute TTL). */
export interface HtmlAccessGrant {
  /** Absolute-path API URL: /api/v1/library/{id}/html-view?t=<token> */
  url: string;
  expiresAt: string;
}

export const libraryApi = {
  getFiles: async (subjectId: string, type?: string, page = 1, pageSize = 20) => {
    const config = await entitlementRequestConfig();
    const res = await apiClient.get(`/library/subject/${subjectId}`, { ...config, params: { type, page, pageSize } });
    return res.data;
  },

  getLectureTextFiles: async (lectureId: string, page = 1, pageSize = 20) => {
    const res = await apiClient.get<PagedLibraryFiles>(`/library/lectures/${lectureId}/text-files`, { ...(await entitlementRequestConfig()), params: { page, pageSize } });
    return res.data;
  },

  getFile: async (id: string): Promise<LibraryFileDetail> => {
    const res = await apiClient.get(`/library/${id}`, await entitlementRequestConfig());
    return res.data;
  },

  getAccess: async (id: string): Promise<FileAccess> => {
    const res = await apiClient.post(`/library/${id}/access`, undefined, await entitlementRequestConfig());
    return res.data;
  },

  /**
   * R51 — issues a single-use, 5-minute HTML view token for the lesson viewer
   * (entitlement is validated server-side before the token exists).
   * Returns { url, expiresAt }: `url` is an absolute-path API URL
   * (`/api/v1/library/{id}/html-view?t=...`) that the player assigns to the
   * iframe — the response carries the lesson's authoritative CSP HEADER, so
   * the browser applies it to the framed document directly (no client-side
   * meta injection happens anywhere anymore).
   */
  issueHtmlAccess: async (id: string): Promise<HtmlAccessGrant> => {
    const res = await apiClient.post<{ url: string; expiresAt: string }>(
      `/library/${id}/html-access`,
      undefined,
      await entitlementRequestConfig(),
    );
    return res.data;
  },

  /**
   * Streams the file body through the API (Push 9): same-origin for the app,
   * so it works even though the storage bucket's presigned URLs carry no CORS
   * headers (direct fetch() of those is blocked by the browser). The API also
   * re-declares the charset for text documents — storage serves text/* without
   * one, which mangles Arabic.
   */
  getContentText: async (id: string): Promise<string> => {
    const res = await apiClient.get<string>(`/library/${id}/content`, {
      ...(await entitlementRequestConfig()),
      responseType: 'text',
      transformResponse: [(data: string) => data],
    });
    return res.data;
  },

  /** Blob variant of the content stream — powers real in-app downloads. */
  getContentBlob: async (id: string): Promise<Blob> => {
    const res = await apiClient.get<Blob>(`/library/${id}/content`, {
      ...(await entitlementRequestConfig()),
      responseType: 'blob',
    });
    return res.data;
  },

  recordView: async (id: string, durationSeconds: number, pagesViewed?: number, completionPercentage?: number) => {
    await apiClient.post(`/library/${id}/view`, { durationSeconds, pagesViewed, completionPercentage }, await entitlementRequestConfig());
  },

  // ===== Wave 11.8 / F2: PDF annotations =====

  /** The calling student's own annotations on one PDF (owner-scoped server-side). */
  getAnnotations: async (fileId: string): Promise<PdfAnnotation[]> => {
    const res = await apiClient.get<PdfAnnotation[]>(`/library/${fileId}/annotations`, await entitlementRequestConfig());
    return res.data;
  },

  /** Idempotent batch: client-id-keyed upserts + owner-scoped deletes, one commit. */
  saveAnnotations: async (fileId: string, batch: SaveAnnotationsBatch): Promise<SaveAnnotationsResult> => {
    const res = await apiClient.post<SaveAnnotationsResult>(`/library/${fileId}/annotations`, batch, await entitlementRequestConfig());
    return res.data;
  },

  toggleFavorite: async (fileId: string, isFavorite: boolean) => {
    const config = await entitlementRequestConfig();
    if (isFavorite) {
      await apiClient.delete(`/favorites/files/${fileId}`, config);
    } else {
      await apiClient.post('/favorites', { libraryFileId: fileId }, config);
    }
  },

  // ===== Wave 12.5.B: PDF page bookmarks (server-persisted; ported from localStorage) =====

  /** The calling student's own page bookmarks on one PDF (owner-scoped, page-ascending). */
  getBookmarks: async (fileId: string): Promise<FileBookmarkDto[]> => {
    const res = await apiClient.get<FileBookmarkDto[]>(`/library/${fileId}/bookmarks`, await entitlementRequestConfig());
    return res.data ?? [];
  },

  /** Adds (or refreshes) the bookmark of one page — idempotent per page server-side. */
  addBookmark: async (fileId: string, page: number, snippet?: string): Promise<FileBookmarkDto> => {
    const res = await apiClient.post<FileBookmarkDto>(
      `/library/${fileId}/bookmarks`,
      { pageNumber: page, snippet: snippet ?? null },
      await entitlementRequestConfig(),
    );
    return res.data;
  },

  /** Deletes one of the caller's bookmark rows by id (owner-only; foreign id → 403). */
  deleteBookmark: async (bookmarkId: string): Promise<void> => {
    await apiClient.delete(`/library/bookmarks/${bookmarkId}`, await entitlementRequestConfig());
  },
};
