using Microsoft.EntityFrameworkCore;
using CMS.Application.Interfaces;
using CMS.Domain.Common;
using CMS.Domain.Entities;
using Microsoft.AspNetCore.DataProtection.EntityFrameworkCore;

namespace CMS.Infrastructure.Persistence;

/// <summary>
/// Main database context for CMS.
/// Uses EF Core 9 + PostgreSQL 16.
/// Applies snake_case naming convention automatically.
/// </summary>
public class ApplicationDbContext : DbContext, IApplicationDbContext, IDataProtectionKeyContext
{
    public ApplicationDbContext(DbContextOptions<ApplicationDbContext> options) : base(options) { }

    // Academic
    public DbSet<University> Universities => Set<University>();
    public DbSet<College> Colleges => Set<College>();
    public DbSet<AcademicYear> AcademicYears => Set<AcademicYear>();
    public DbSet<Semester> Semesters => Set<Semester>();
    public DbSet<Subject> Subjects => Set<Subject>();
    public DbSet<Lecture> Lectures => Set<Lecture>();

    // Questions
    public DbSet<Question> Questions => Set<Question>();
    public DbSet<QuestionOption> QuestionOptions => Set<QuestionOption>();
    public DbSet<QuestionImage> QuestionImages => Set<QuestionImage>();
    public DbSet<Exam> Exams => Set<Exam>();
    public DbSet<ExamQuestion> ExamQuestions => Set<ExamQuestion>();
    public DbSet<ExamSession> ExamSessions => Set<ExamSession>();
    public DbSet<ExamSessionQuestion> ExamSessionQuestions => Set<ExamSessionQuestion>();
    public DbSet<AttemptLog> AttemptLogs => Set<AttemptLog>();
    public DbSet<ErrorReport> ErrorReports => Set<ErrorReport>();

    // Wave 14.1 (D1/D13): exam-course bundles + DB-backed practice tracking
    public DbSet<ExamCourse> ExamCourses => Set<ExamCourse>();
    public DbSet<ExamCourseItem> ExamCourseItems => Set<ExamCourseItem>();
    public DbSet<PracticeSession> PracticeSessions => Set<PracticeSession>();
    public DbSet<PracticeAnswer> PracticeAnswers => Set<PracticeAnswer>();

    // Library
    public DbSet<LibraryFile> LibraryFiles => Set<LibraryFile>();
    public DbSet<LibraryView> LibraryViews => Set<LibraryView>();
    public DbSet<LectureCompletion> LectureCompletions => Set<LectureCompletion>();
    // Wave 11.8 / F2: student PDF annotations (one row per annotation, client-id-keyed)
    public DbSet<FileAnnotation> FileAnnotations => Set<FileAnnotation>();
    // Wave 12.5.B: student PDF page bookmarks (one row per bookmarked page, unique per page)
    public DbSet<FileBookmark> FileBookmarks => Set<FileBookmark>();

    // Push 4 / Track 4: courses and episodes
    public DbSet<Course> Courses => Set<Course>();
    public DbSet<CourseEpisode> CourseEpisodes => Set<CourseEpisode>();

    // Users
    public DbSet<Student> Students => Set<Student>();
    public DbSet<Admin> Admins => Set<Admin>();
    public DbSet<AdminRole> AdminRoles => Set<AdminRole>();
    public DbSet<AdminPermission> AdminPermissions => Set<AdminPermission>();
    public DbSet<DeviceBinding> DeviceBindings => Set<DeviceBinding>();
    public DbSet<Favorite> Favorites => Set<Favorite>();
    // W15.0: student-owned custom favorites lists (named question collections)
    public DbSet<FavoriteList> FavoriteLists => Set<FavoriteList>();
    public DbSet<FavoriteListItem> FavoriteListItems => Set<FavoriteListItem>();

    // Push 10.0: media bookmarks + playback progress
    public DbSet<MediaBookmark> MediaBookmarks => Set<MediaBookmark>();
    public DbSet<PlaybackProgress> PlaybackProgress => Set<PlaybackProgress>();

    // Subscriptions and entitlement grants
    public DbSet<CodeBatch> CodeBatches => Set<CodeBatch>();
    public DbSet<SubscriptionCode> SubscriptionCodes => Set<SubscriptionCode>();
    public DbSet<StudentSubscription> StudentSubscriptions => Set<StudentSubscription>();

    // Security sessions and installations
    public DbSet<UserSession> UserSessions => Set<UserSession>();
    public DbSet<UserInstallation> UserInstallations => Set<UserInstallation>();

    // Push 2 / Track 2: admin activity monitor
    public DbSet<AdminActivityLog> AdminActivityLogs => Set<AdminActivityLog>();

    // Notifications and security audit
    public DbSet<Notification> Notifications => Set<Notification>();
    public DbSet<NotificationDelivery> NotificationDeliveries => Set<NotificationDelivery>();
    public DbSet<SecurityLog> SecurityLogs => Set<SecurityLog>();
    public DbSet<OfflinePackageRecord> OfflinePackageRecords => Set<OfflinePackageRecord>();
    public DbSet<OfflineKeyReleaseLog> OfflineKeyReleaseLogs => Set<OfflineKeyReleaseLog>();

    // System configuration
    public DbSet<SystemSetting> SystemSettings => Set<SystemSetting>();

    // PR-7 (Settings + Role Studio): append-only settings mutation history
    public DbSet<SystemSettingHistory> SystemSettingHistories => Set<SystemSettingHistory>();

    // Wave 16.5: admin-managed site content pages (Terms / Privacy / Contact)
    public DbSet<ContentPage> ContentPages => Set<ContentPage>();

    // Wave 16.2c: ASP.NET Core Data Protection key ring (PersistKeysToDbContext —
    // Program.cs wires it in). One row per generated key; durable in PostgreSQL so
    // Render redeploys cannot invalidate existing auth state.
    public DbSet<DataProtectionKey> DataProtectionKeys => Set<DataProtectionKey>();

    protected override void OnModelCreating(ModelBuilder modelBuilder)
    {
        // Apply all IEntityTypeConfiguration from this assembly
        modelBuilder.ApplyConfigurationsFromAssembly(typeof(ApplicationDbContext).Assembly);

        // Wave 16.2c: Data Protection key ring table. Explicit snake_case table/column
        // names keep the naming uniform with the rest of the schema (no global naming
        // convention is registered, so every other table also names itself explicitly).
        modelBuilder.Entity<DataProtectionKey>(entity =>
        {
            entity.ToTable("data_protection_keys");
            entity.Property(x => x.FriendlyName).HasColumnName("friendly_name");
            entity.Property(x => x.Xml).HasColumnName("xml");
        });

        // Security and entitlement lookup constraints.
        modelBuilder.Entity<UserSession>(entity =>
        {
            entity.HasIndex(x => x.RefreshTokenHash).IsUnique();
            entity.HasIndex(x => new { x.FamilyId, x.Status });
            entity.HasIndex(x => new { x.UserId, x.InstallationId, x.Status });
            entity.Property(x => x.DeviceDetails).HasColumnType("jsonb");
            // Push 2 / Track 2: partial index serving the idle-session sweeper.
            entity.HasIndex(x => new { x.Status, x.LastActivityAt })
                .HasDatabaseName("ix_user_sessions_sweeper")
                .HasFilter("closed_at IS NULL AND status = 1");
        });
        modelBuilder.Entity<UserInstallation>(entity =>
        {
            entity.HasIndex(x => new { x.UserId, x.InstallationId }).IsUnique();
        });
        modelBuilder.Entity<SubscriptionCode>(entity =>
        {
            entity.HasIndex(x => x.Code).IsUnique();
            entity.HasIndex(x => x.BatchId);
            entity.HasIndex(x => new { x.Status, x.ScopeSubjectId });
        });
        modelBuilder.Entity<StudentSubscription>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.SubscriptionCodeId }).IsUnique();
            entity.HasIndex(x => new { x.StudentId, x.Status, x.ExpiresAt });
        });
        modelBuilder.Entity<LectureCompletion>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.LectureId }).IsUnique();
            entity.HasIndex(x => new { x.StudentId, x.CompletedAt });
        });
        modelBuilder.Entity<SecurityLog>(entity =>
        {
            entity.HasIndex(x => new { x.CorrelationId, x.CreatedAt });
            entity.HasIndex(x => x.CreatedAt);
        });
        modelBuilder.Entity<OfflinePackageRecord>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.IdempotencyHash }).IsUnique();
            entity.HasIndex(x => new { x.StudentId, x.InstallationId, x.Status });
            entity.HasIndex(x => x.ExpiresAt);
            entity.Property(x => x.ManifestJson).HasColumnType("jsonb");
        });
        modelBuilder.Entity<OfflineKeyReleaseLog>(entity =>
        {
            entity.HasIndex(x => new { x.PackageId, x.OccurredAt });
            entity.HasIndex(x => new { x.StudentId, x.InstallationId, x.Action });
            entity.HasOne(x => x.Package).WithMany().HasForeignKey(x => x.PackageId).OnDelete(DeleteBehavior.Cascade);
        });
        modelBuilder.Entity<AdminActivityLog>(entity =>
        {
            // Push 2 / Track 2: activity-monitor lookup indices. The composite is DESC on
            // created_at because the monitor renders newest actions first.
            entity.HasIndex(x => new { x.AdminId, x.CreatedAt })
                .HasDatabaseName("ix_admin_activity_logs_admin_created")
                .IsDescending(false, true);
            entity.HasIndex(x => x.ActionType)
                .HasDatabaseName("ix_admin_activity_logs_action_type");
            entity.HasIndex(x => x.SessionId);
            entity.Property(x => x.Metadata).HasColumnType("jsonb");
            entity.Property(x => x.ResourceId).HasMaxLength(100);
            entity.HasOne(x => x.Admin).WithMany().HasForeignKey(x => x.AdminId).OnDelete(DeleteBehavior.Restrict);
        });
        modelBuilder.Entity<AdminRole>(entity =>
        {
            entity.Property(x => x.IsActive).HasDefaultValue(true);
            // Push 3 / Track 3: UI permission keys (view:/tab:/btn:) as a JSON array.
            // NULL = unconfigured = full access (zero behavior change for existing roles).
            // A GIN index may be added later if cross-role key queries are ever needed —
            // deliberately NOT added now (Q1 decision: column approach, no index yet).
            entity.Property(x => x.UiPermissions).HasColumnType("jsonb");
        });
        // P1-10: Map Notification.Sender navigation to SentBy FK (not auto-generated sender_id)
        modelBuilder.Entity<Notification>(entity =>
        {
            entity.HasOne(n => n.Sender).WithMany().HasForeignKey(n => n.SentBy).OnDelete(DeleteBehavior.Restrict);
        });
        // P1-09: ErrorReport navigation relationships for moderation
        modelBuilder.Entity<ErrorReport>(entity =>
        {
            entity.HasOne(x => x.Assignee).WithMany().HasForeignKey(x => x.AssignedTo).OnDelete(DeleteBehavior.SetNull);
            entity.HasOne(x => x.Reviewer).WithMany().HasForeignKey(x => x.ReviewedBy).OnDelete(DeleteBehavior.SetNull);
            // Push 11.5.3 (N7): register the production-only composite index (created by
            // Phase55, absent from the model snapshot) so the model matches prod 1:1.
            // Consumed by Phase59AddErrorReportForeignKeys (guarded SQL).
            entity.HasIndex(x => new { x.Status, x.AssignedTo })
                .HasDatabaseName("ix_error_reports_status_assigned_to");
            // Wave 14.1 (D10/D12): per-question report table lookup. The composite
            // supersedes the conventional single-column FK index (leading-column rule).
            entity.HasIndex(x => new { x.QuestionId, x.Status });
        });
        modelBuilder.Entity<SystemSetting>(entity =>
        {
            entity.HasIndex(x => x.Key).IsUnique();
            entity.HasIndex(x => x.Category);
            entity.Property(x => x.Key).HasMaxLength(100).IsRequired();
            entity.Property(x => x.Value).HasMaxLength(2000).IsRequired();
            entity.Property(x => x.Description).HasMaxLength(500);
            entity.Property(x => x.Category).HasMaxLength(50);
            entity.HasOne(x => x.UpdatedByAdmin).WithMany().HasForeignKey(x => x.UpdatedBy).OnDelete(DeleteBehavior.SetNull);
        });
        // PR-7 (Settings + Role Studio): settings mutation history. Plain index on key for
        // the "history of one setting" lookup; deliberately NOT an FK — history rows must
        // survive a setting row being deleted/recreated (append-only audit). The table name
        // is pinned explicitly (singular, like the audit surface it serves) because the
        // DbSet-derived default would pluralize it.
        modelBuilder.Entity<SystemSettingHistory>(entity =>
        {
            entity.ToTable("system_setting_history");
            entity.HasIndex(x => x.Key).HasDatabaseName("ix_system_setting_history_key");
            entity.Property(x => x.Key).HasMaxLength(100).IsRequired();
            entity.Property(x => x.OldValue).HasMaxLength(2000);
            entity.Property(x => x.NewValue).HasMaxLength(2000).IsRequired();
            entity.Property(x => x.Reason).HasMaxLength(16).IsRequired();
        });
        // Wave 16.5 — admin-managed site content pages (Terms / Privacy / Contact).
        // Slug-addressed (URL-facing), Arabic title + markdown-lite body, audited via
        // UpdatedAt/UpdatedBy. No FK on UpdatedBy — legal content is never cascade-deleted
        // with an admin account (SetNull semantics not worth the FK here).
        modelBuilder.Entity<ContentPage>(entity =>
        {
            entity.HasIndex(x => x.Slug).IsUnique();
            entity.Property(x => x.Slug).HasMaxLength(64).IsRequired();
            entity.Property(x => x.TitleAr).HasMaxLength(200).IsRequired();
            entity.Property(x => x.BodyAr).HasMaxLength(20_000).IsRequired();
            entity.HasIndex(x => x.UpdatedAt);
        });
        modelBuilder.Entity<ExamQuestion>(entity =>
        {
            entity.HasIndex(x => new { x.ExamId, x.QuestionId }).IsUnique();
            entity.HasIndex(x => new { x.ExamId, x.SortOrder }).IsUnique();
            entity.HasOne(x => x.Exam).WithMany(x => x.ExamQuestions).HasForeignKey(x => x.ExamId).OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.Question).WithMany(x => x.ExamQuestions).HasForeignKey(x => x.QuestionId).OnDelete(DeleteBehavior.Restrict);
        });
        modelBuilder.Entity<ExamSessionQuestion>(entity =>
        {
            entity.HasIndex(x => new { x.ExamSessionId, x.SortOrder }).IsUnique();
            entity.HasIndex(x => new { x.ExamSessionId, x.SourceQuestionId }).IsUnique().HasFilter("source_question_id IS NOT NULL");
            entity.HasOne(x => x.ExamSession).WithMany(x => x.SessionQuestions).HasForeignKey(x => x.ExamSessionId).OnDelete(DeleteBehavior.Cascade);
            entity.Property(x => x.OptionsJson).HasColumnType("jsonb");
            entity.Property(x => x.TagsJson).HasColumnType("jsonb");
            entity.Property(x => x.ImagesJson).HasColumnType("jsonb");
        });
        modelBuilder.Entity<ExamSession>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.ExamId }).IsUnique().HasFilter("status = 0");
            entity.HasIndex(x => new { x.ExamId, x.Status, x.CompletedAt });
            entity.HasIndex(x => x.ExpiresAt);
            // Push 11.5.2 (N8): register the production-only column so the model snapshot
            // matches prod 1:1. Added by Phase58RestoreCountsAgainstLimit (guarded SQL).
            entity.Property(e => e.CountsAgainstLimit)
                .HasColumnName("counts_against_limit")
                .HasDefaultValue(true)
                .IsRequired();
        });
        modelBuilder.Entity<AttemptLog>(entity =>
        {
            entity.HasIndex(x => new { x.ExamSessionId, x.QuestionId }).IsUnique().HasFilter("exam_session_id IS NOT NULL");
            // F4 — idempotent-redelivery lookup key (student + AttemptKey).
            // UNIQUE (partial): legacy rows and pre-F4 clients carry NULL keys,
            // which PostgreSQL's partial index excludes — but any two rows that
            // DO carry the same key for one student are a duplicate redelivery,
            // and the database itself now rejects the second grade (the F4
            // audit's H1: check-then-act dedup raced under concurrent syncs).
            entity.HasIndex(x => new { x.StudentId, x.AttemptKey }).IsUnique().HasFilter("attempt_key IS NOT NULL");
            entity.HasOne(x => x.ExamSessionQuestion).WithMany().HasForeignKey(x => x.ExamSessionQuestionId).OnDelete(DeleteBehavior.Restrict);
        });

        // Push 4 / Track 4: courses and episodes. Episodes cascade with their course;
        // courses are Restrict against subject hard-deletes (subjects are soft-deleted in
        // practice — a hard delete must never silently destroy course content).
        modelBuilder.Entity<Course>(entity =>
        {
            entity.HasIndex(x => x.SubjectId);
            // W20.3 — the student-facing six-digit public code (unique per table;
            // NULL only on pre-backfill rows, and Postgres unique indexes allow
            // multiple NULLs, so the additive migration needs no default value).
            entity.Property(x => x.PublicCode).HasMaxLength(6);
            entity.HasIndex(x => x.PublicCode).IsUnique();
            entity.HasOne(x => x.Subject).WithMany(x => x.Courses).HasForeignKey(x => x.SubjectId).OnDelete(DeleteBehavior.Restrict);
        });
        modelBuilder.Entity<CourseEpisode>(entity =>
        {
            entity.HasIndex(x => x.CourseId);
            entity.HasIndex(x => new { x.CourseId, x.EpisodeNumber }).IsUnique();
            entity.HasOne(x => x.Course).WithMany(x => x.Episodes).HasForeignKey(x => x.CourseId).OnDelete(DeleteBehavior.Cascade);
        });

        // Push 10.0: media bookmarks + playback progress. The polymorphic AssetId has NO
        // database-level FK (library_files vs course_episodes is decided by asset_type and
        // validated in the application layer); StudentId cascades so a deleted student's
        // rows disappear with them.
        modelBuilder.Entity<MediaBookmark>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.AssetType, x.AssetId, x.StartSeconds, x.EndSeconds }).IsUnique();
            entity.HasIndex(x => new { x.StudentId, x.CreatedAt });
            entity.Property(x => x.Label).HasMaxLength(100).IsRequired();
            entity.Property(x => x.Note).HasMaxLength(500);
            entity.HasOne(x => x.Student).WithMany().HasForeignKey(x => x.StudentId).OnDelete(DeleteBehavior.Cascade);
        });
        modelBuilder.Entity<PlaybackProgress>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.AssetType, x.AssetId }).IsUnique();
            entity.Property(x => x.CompletionPercent).HasPrecision(5, 2);
            entity.HasOne(x => x.Student).WithMany().HasForeignKey(x => x.StudentId).OnDelete(DeleteBehavior.Cascade);
        });

        // Wave 11.8 / F2: student PDF annotations. Both FKs cascade (annotations are
        // student-private derivatives — a hard-deleted file or student must not leave
        // orphan rows). No unique constraint on (FileId, StudentId): many annotations
        // per page are legal. The jsonb payload carries page-normalized geometry.
        modelBuilder.Entity<FileAnnotation>(entity =>
        {
            entity.HasIndex(x => new { x.FileId, x.StudentId });
            entity.HasIndex(x => new { x.StudentId, x.FileId, x.CreatedAt });
            entity.Property(x => x.Payload).HasColumnType("jsonb");
            entity.HasOne(x => x.File).WithMany().HasForeignKey(x => x.FileId).OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.Student).WithMany().HasForeignKey(x => x.StudentId).OnDelete(DeleteBehavior.Cascade);
        });

        // Wave 12.5.B: page bookmarks — one row per bookmarked page per student per file.
        // The unique triple is the idempotency contract: re-adding a bookmarked page
        // refreshes the snippet instead of inserting a duplicate (the localStorage
        // module's dedupe-by-page behavior, now enforced by the database).
        modelBuilder.Entity<FileBookmark>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.FileId, x.PageNumber }).IsUnique();
            entity.HasIndex(x => new { x.StudentId, x.CreatedAt });
            entity.Property(x => x.Snippet).HasMaxLength(120);
            entity.HasOne(x => x.File).WithMany().HasForeignKey(x => x.FileId).OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.Student).WithMany().HasForeignKey(x => x.StudentId).OnDelete(DeleteBehavior.Cascade);
        });

        // Wave 14.1 (D1): exam-course bundles ("الدورات الامتحانية"). Subject is RESTRICT
        // (same ruling as Course — subjects are soft-deleted in practice; a hard delete
        // must never destroy sellable bundles). The (SubjectId, Year, Semester) composite
        // serves the D4 academic-filter browsing queries; it also covers the FK column.
        modelBuilder.Entity<ExamCourse>(entity =>
        {
            entity.HasIndex(x => new { x.SubjectId, x.Year, x.Semester });
            entity.Property(x => x.NameAr).HasMaxLength(200);
            entity.Property(x => x.NameEn).HasMaxLength(200);
            entity.Property(x => x.CoverUrl).HasMaxLength(500);
            entity.HasOne(x => x.Subject).WithMany().HasForeignKey(x => x.SubjectId).OnDelete(DeleteBehavior.Restrict);
        });
        // Wave 14.1 (D6): join rows to bank exams; (ExamCourseId, ExamId) UNIQUE — an
        // exam ships at most once per bundle. Both sides cascade: a join row has no
        // meaning without either side.
        modelBuilder.Entity<ExamCourseItem>(entity =>
        {
            entity.HasIndex(x => new { x.ExamCourseId, x.ExamId }).IsUnique();
            entity.HasOne(x => x.ExamCourse).WithMany(x => x.Items).HasForeignKey(x => x.ExamCourseId).OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.Exam).WithMany().HasForeignKey(x => x.ExamId).OnDelete(DeleteBehavior.Cascade);
        });
        // Wave 14.1 (D13): DB-backed practice tracking. Student cascades (private
        // derivative); the model exam is RESTRICT — never silently delete exam history.
        modelBuilder.Entity<PracticeSession>(entity =>
        {
            entity.HasIndex(x => new { x.StudentId, x.Status });
            entity.HasOne(x => x.Student).WithMany().HasForeignKey(x => x.StudentId).OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.ExamModel).WithMany().HasForeignKey(x => x.ExamModelId).OnDelete(DeleteBehavior.Restrict);
        });
        // Wave 16.2 (C3-3): Question → exam-course ("دورة") anchor — an optional scope
        // annotation, never ownership. Restrict follows the standing ruling that a hard
        // delete must never silently rewrite content rows: deleting a دورة that still
        // anchors questions is rejected; questions detach explicitly via SetSemesterCourse(null)
        // (returning to bank-wide). The FK index serves the C3-1 random-draw filter.
        modelBuilder.Entity<Question>(entity =>
        {
            entity.HasOne(question => question.SemesterCourse)
                .WithMany()
                .HasForeignKey(question => question.SemesterCourseId)
                .OnDelete(DeleteBehavior.Restrict);
            entity.HasIndex(question => question.SemesterCourseId);
        });
        // Wave 14.1 (D13): one saved answer per (session, question) query path. The
        // session cascades with its owner; Question is RESTRICT (D2 spirit — a question
        // with answer history must not hard-delete silently).
        modelBuilder.Entity<PracticeAnswer>(entity =>
        {
            entity.HasIndex(x => new { x.PracticeSessionId, x.QuestionId });
            entity.HasOne(x => x.PracticeSession).WithMany(x => x.Answers).HasForeignKey(x => x.PracticeSessionId).OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.Question).WithMany().HasForeignKey(x => x.QuestionId).OnDelete(DeleteBehavior.Restrict);
        });

        // Push 10.3: rich media metadata + transcoding lifecycle. Title already existed on
        // both entities (no length ALTER — a live-data resize could fail the migration apply);
        // the caps below apply to NEW columns only. LibraryFile.Description predates 10.3 and
        // keeps its existing unbounded mapping for the same reason.
        modelBuilder.Entity<CourseEpisode>(entity =>
        {
            entity.Property(x => x.Description).HasMaxLength(1000);
            entity.Property(x => x.HlsKey).HasMaxLength(600);
        });
        modelBuilder.Entity<LibraryFile>(entity =>
        {
            entity.Property(x => x.HlsKey).HasMaxLength(600);
            // W20.3 — same public-code contract as Course (see the Course config).
            entity.Property(x => x.PublicCode).HasMaxLength(6);
            entity.HasIndex(x => x.PublicCode).IsUnique();
        });

        // Auto snake_case naming
        foreach (var entity in modelBuilder.Model.GetEntityTypes())
        {
            entity.SetTableName(ToSnakeCase(entity.GetTableName()));

            foreach (var property in entity.GetProperties())
            {
                property.SetColumnName(ToSnakeCase(property.Name));
            }

            foreach (var key in entity.GetKeys())
            {
                key.SetName(ToSnakeCase(key.GetName()));
            }

            foreach (var index in entity.GetIndexes())
            {
                index.SetDatabaseName(ToSnakeCase(index.GetDatabaseName()));
            }

            foreach (var fk in entity.GetForeignKeys())
            {
                fk.SetConstraintName(ToSnakeCase(fk.GetConstraintName()));
            }
        }

        // Table-scoped constraints must be configured after the legacy naming loop above,
        // which otherwise replaces the table mapping and drops relational annotations.
        modelBuilder.Entity<CourseEpisode>(entity =>
        {
            entity.ToTable(table => table.HasCheckConstraint("ck_course_episodes_source",
                "(source_type = 1) OR (file_key IS NOT NULL)"));
        });
        modelBuilder.Entity<Favorite>(entity =>
        {
            // Push 11.3 — ternary CHECK: exactly one of question/file/episode must be set.
            entity.ToTable(table => table.HasCheckConstraint("ck_favorites_exactly_one_target",
                "(question_id IS NOT NULL AND library_file_id IS NULL AND course_episode_id IS NULL) OR (question_id IS NULL AND library_file_id IS NOT NULL AND course_episode_id IS NULL) OR (question_id IS NULL AND library_file_id IS NULL AND course_episode_id IS NOT NULL)"));
            entity.HasIndex(x => new { x.StudentId, x.QuestionId })
                .HasDatabaseName("ix_favorites_student_id_question_id")
                .IsUnique()
                .HasFilter("question_id IS NOT NULL");
            entity.HasIndex(x => new { x.StudentId, x.LibraryFileId })
                .HasDatabaseName("ix_favorites_student_id_library_file_id")
                .IsUnique()
                .HasFilter("library_file_id IS NOT NULL");
            // Push 11.3 — episode favorites: one row per (student, episode).
            entity.HasIndex(x => new { x.StudentId, x.CourseEpisodeId })
                .HasDatabaseName("ix_favorites_student_id_course_episode_id")
                .IsUnique()
                .HasFilter("course_episode_id IS NOT NULL");
            // Restrict (NOT cascade) on purpose: deleting an episode must NOT silently
            // delete students' favorites (data-loss risk). Cleanup of orphan favorites is
            // a separate administrative concern, deliberately not bundled here.
            entity.HasOne(x => x.CourseEpisode)
                .WithMany()
                .HasForeignKey(x => x.CourseEpisodeId)
                .OnDelete(DeleteBehavior.Restrict);
        });

        // W15.0 — custom favorites lists: header + join rows. Kept separate from the flat
        // polymorphic favorites bucket (see the FavoriteList entity docblock): membership
        // is (list, question)-scoped, so the same question MAY appear in several lists.
        modelBuilder.Entity<FavoriteList>(entity =>
        {
            entity.Property(x => x.Name).HasMaxLength(100);
            entity.Property(x => x.Description).HasMaxLength(500);
            entity.Property(x => x.Color).HasMaxLength(20);
            entity.HasIndex(x => x.StudentId)
                .HasDatabaseName("ix_favorite_lists_student_id");
            // Student-owned data: cascade with the student, exactly like Favorite.StudentId.
            entity.HasOne(x => x.Student)
                .WithMany(x => x.FavoriteLists)
                .HasForeignKey(x => x.StudentId)
                .OnDelete(DeleteBehavior.Cascade);
        });
        modelBuilder.Entity<FavoriteListItem>(entity =>
        {
            // One membership row per (list, question) — multi-list membership is the point.
            entity.HasIndex(x => new { x.FavoriteListId, x.QuestionId })
                .HasDatabaseName("ix_favorite_list_items_favorite_list_id_question_id")
                .IsUnique();
            // Reverse lookup: "which of MY lists contain this question" (the picker).
            entity.HasIndex(x => x.QuestionId)
                .HasDatabaseName("ix_favorite_list_items_question_id");
            // Both FKs cascade (ExamCourseItem precedent): a membership row is meaningless
            // without its list OR its question.
            entity.HasOne(x => x.List)
                .WithMany(x => x.Items)
                .HasForeignKey(x => x.FavoriteListId)
                .OnDelete(DeleteBehavior.Cascade);
            entity.HasOne(x => x.Question)
                .WithMany(x => x.FavoriteListItems)
                .HasForeignKey(x => x.QuestionId)
                .OnDelete(DeleteBehavior.Cascade);
        });

        modelBuilder.Entity<MediaBookmark>(entity =>
        {
            entity.ToTable(table => table.HasCheckConstraint("ck_media_bookmarks_range",
                "(end_seconds > start_seconds AND start_seconds >= 0)"));
        });

        // Wave 11.8 / F2: a PDF annotation must anchor to a real (1-indexed) page.
        modelBuilder.Entity<FileAnnotation>(entity =>
        {
            entity.ToTable(table => table.HasCheckConstraint("ck_file_annotations_page",
                "(page_number >= 1)"));
        });

        // Wave 12.5.B: a page bookmark must anchor to a real (1-indexed) page.
        modelBuilder.Entity<FileBookmark>(entity =>
        {
            entity.ToTable(table => table.HasCheckConstraint("ck_file_bookmarks_page",
                "(page_number >= 1)"));
        });

        // Push 10.3: partial indexes for the admin pipeline views (pending/failed sweeps).
        // Filtered = NULL rows (non-video + legacy assets) stay out of the index entirely.
        modelBuilder.Entity<CourseEpisode>(entity =>
        {
            entity.HasIndex(x => x.ProcessingStatus)
                .HasDatabaseName("ix_course_episodes_processing_status")
                .HasFilter("processing_status IS NOT NULL");
        });
        modelBuilder.Entity<LibraryFile>(entity =>
        {
            entity.HasIndex(x => x.ProcessingStatus)
                .HasDatabaseName("ix_library_files_processing_status")
                .HasFilter("processing_status IS NOT NULL");

            // Wave 11.9 — Ghostscript pipeline sweep/views (same filtered convention).
            entity.HasIndex(x => x.PdfProcessingStatus)
                .HasDatabaseName("ix_library_files_pdf_processing_status")
                .HasFilter("pdf_processing_status IS NOT NULL");

            // PR-5 — retention lifecycle sweep (tombstoned/quarantined management view).
            entity.HasIndex(x => x.RetentionState)
                .HasDatabaseName("ix_library_files_retention_state")
                .HasFilter("retention_state IS NOT NULL");
        });

        base.OnModelCreating(modelBuilder);
    }

    public override Task<int> SaveChangesAsync(CancellationToken cancellationToken = default)
    {
        // Auto-update UpdatedAt on modified entities
        foreach (var entry in ChangeTracker.Entries<BaseEntity>())
        {
            if (entry.State == EntityState.Modified)
            {
                entry.Entity.GetType().GetProperty("UpdatedAt")?.SetValue(entry.Entity, DateTime.UtcNow);
            }
        }

        return base.SaveChangesAsync(cancellationToken);
    }

    private static string ToSnakeCase(string? name)
    {
        if (string.IsNullOrEmpty(name)) return name ?? string.Empty;
        return System.Text.RegularExpressions.Regex.Replace(name, "([a-z0-9])([A-Z])", "$1_$2").ToLowerInvariant();
    }
}
