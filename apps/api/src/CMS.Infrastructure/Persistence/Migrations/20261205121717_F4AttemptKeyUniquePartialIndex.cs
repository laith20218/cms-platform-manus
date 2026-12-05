using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace CMS.Infrastructure.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class F4AttemptKeyUniquePartialIndex : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropIndex(
                name: "ix_attempt_logs_student_id_attempt_key",
                table: "attempt_logs");

            migrationBuilder.CreateIndex(
                name: "ix_attempt_logs_student_id_attempt_key",
                table: "attempt_logs",
                columns: new[] { "student_id", "attempt_key" },
                unique: true,
                filter: "attempt_key IS NOT NULL");
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropIndex(
                name: "ix_attempt_logs_student_id_attempt_key",
                table: "attempt_logs");

            migrationBuilder.CreateIndex(
                name: "ix_attempt_logs_student_id_attempt_key",
                table: "attempt_logs",
                columns: new[] { "student_id", "attempt_key" });
        }
    }
}
