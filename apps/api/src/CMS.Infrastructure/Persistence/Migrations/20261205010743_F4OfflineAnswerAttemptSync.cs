using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace CMS.Infrastructure.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class F4OfflineAnswerAttemptSync : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropIndex(
                name: "ix_attempt_logs_student_id",
                table: "attempt_logs");

            migrationBuilder.AddColumn<string>(
                name: "attempt_key",
                table: "attempt_logs",
                type: "text",
                nullable: true);

            migrationBuilder.AddColumn<DateTime>(
                name: "graded_at",
                table: "attempt_logs",
                type: "timestamp with time zone",
                nullable: true);

            migrationBuilder.CreateIndex(
                name: "ix_attempt_logs_student_id_attempt_key",
                table: "attempt_logs",
                columns: new[] { "student_id", "attempt_key" });
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropIndex(
                name: "ix_attempt_logs_student_id_attempt_key",
                table: "attempt_logs");

            migrationBuilder.DropColumn(
                name: "attempt_key",
                table: "attempt_logs");

            migrationBuilder.DropColumn(
                name: "graded_at",
                table: "attempt_logs");

            migrationBuilder.CreateIndex(
                name: "ix_attempt_logs_student_id",
                table: "attempt_logs",
                column: "student_id");
        }
    }
}
