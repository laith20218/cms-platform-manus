using CMS.Domain.Entities;
using CMS.Domain.Exceptions;
using FluentAssertions;

namespace CMS.Tests.Unit.Domain;

/// <summary>
/// Offline follow-up (Owner decision, req. 19) — the institutional student number
/// (the watermark identity): set/trim/clear semantics, the 32-character cap, and
/// the «غير متوفر» design rule (null stays null — it is never faked with the phone).
/// </summary>
public class StudentNumberTests
{
    [Fact]
    public void SetStudentNumber_TrimsAndStores()
    {
        var student = Student.Create("0991234567", "hashed_password_123", "أحمد العبد الله");
        student.SetStudentNumber("  MED-2026-0147  ");
        student.StudentNumber.Should().Be("MED-2026-0147");
    }

    [Fact]
    public void SetStudentNumber_NullOrWhitespace_Clears()
    {
        var student = Student.Create("0991234567", "hashed_password_123", "أحمد العبد الله");
        student.SetStudentNumber("MED-2026-0147");
        student.StudentNumber.Should().NotBeNull();

        student.SetStudentNumber(null);
        student.StudentNumber.Should().BeNull();

        student.SetStudentNumber("   ");
        student.StudentNumber.Should().BeNull("a blank number is NO number — «غير متوفر», never a fake value");
    }

    [Fact]
    public void SetStudentNumber_LongerThan32Characters_IsRejected()
    {
        var student = Student.Create("0991234567", "hashed_password_123", "أحمد العبد الله");
        var act = () => student.SetStudentNumber(new string('x', 33));
        act.Should().Throw<DomainException>().Which.ErrorCode.Should().Be("STUDENT_NUMBER_TOO_LONG");
    }

    [Fact]
    public void SetStudentNumber_Exactly32Characters_IsAccepted()
    {
        var student = Student.Create("0991234567", "hashed_password_123", "أحمد العبد الله");
        student.SetStudentNumber(new string('x', 32));
        student.StudentNumber.Should().HaveLength(32);
    }

    [Fact]
    public void DefaultStudent_HasNoStudentNumber()
    {
        var student = Student.Create("0991234567", "hashed_password_123", "أحمد العبد الله");
        student.StudentNumber.Should().BeNull(
            "legacy students have no institutional number — clients render «غير متوفر»");
    }
}
