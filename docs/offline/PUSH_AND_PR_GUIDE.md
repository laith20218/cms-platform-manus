# PUSH_AND_PR_GUIDE.md — دليل المالك لدفع فروع المتابعة وفتح PRs وإغلاق PR #229

> أُنشئ في 2026-12-07. السبب: توكن GitHub المزوَّد كان **مرفوضًا (401 Bad credentials)** فتوقفت كل عمليات الكتابة.
> نفّذ الخطوات التالية من جهازك بمعرّفك المفوَّض (باسمك أو بخدمة موثوقة). لا يطلب منك هذا الدليل لصق أي أسرار هنا.

## 0) المتطلبات

- أذونات على `laith20218/cms-platform-manus`: دفع فروع + فتح/غلق PRs + دمج (بعد CI الأخضر).
- نسخة العمل المرفقة (bundle أو التطبيقات أدناه) — أو أعد إنتاجها محليًا (انظر §1).

## 1) الحصول على الشغل

### الخيار (أ) — من حزمة الـ bundle المرفقة (الأسرع، لا شبكة مطلوبة بعد التنزيل)
```bash
git clone offline-followup.bundle cms-platform-manus -b offline/followup-integration
cd cms-platform-manus
git branch -a | grep offline/   # سترى كل الفروع السبعة
```

### الخيار (ب) — من سلسلة الـ patches المرفقة (فوق استنساخ نظيف من main)
```bash
git clone https://github.com/laith20218/cms-platform-manus.git
cd cms-platform-manus
git am ../patches/*.patch   # بترتيب الأسماء (مضبوط داخل كل ملف)
# أو فرعًا فرعًا: git am ../patches/01-...patch إلخ
```
(كل patch مُولَّد بـ `git format-patch` بترتيب تبعيات صحيح: 01 A1 → 02 A2 → 03 A3(+follow-up) → 04 C → 05 B → 06 docs/integration.)

## 2) إغلاق PR #229 (بدون دمج، مع الإبقاء على الفرع!)

من واجهة GitHub: PR #229 → زر **Close pull request** (وليس Merge). أو:
```bash
curl -X PATCH -H "Authorization: Bearer <TOKEN-الخاص-بك-فقط>" \
  -H "Accept: application/vnd.github+json" \
  https://api.github.com/repos/laith20218/cms-platform-manus/pulls/229 \
  -d '{"state":"closed"}'
```
**لا تحذف** فرع `feat/offline-experience-implementation` (قرار المالك في المهمة).
الأدلة: `PR229_REVIEW_NOTE.md` (تعارض 6 ملفات + خلل TDZ بسطره + التصنيف).

## 3) دفع الفروع وفتح الـ PRs (الترتيب الموصى)

```bash
git push origin offline/api-native-session-exchange offline/api-revocation-source \
  offline/api-student-number offline/api-contracts \
  offline/student-web-offline-followup offline/android-offline-followup \
  offline/followup-integration
```

ثم افتح 6 PRs (الواجهة أو `gh pr create`). عناوين/أوصاف جاهزة مختصرة:

1. **PR-A1** ← `offline/api-native-session-exchange` → base `main`
   عقد تبديل الجلسة الأصلية: `POST /api/v1/auth/native-exchange` (24 ساعة access-only، لا refresh، تحقق خادمي للتوكن+الجلسة+الحساب) + 21 اختبار. *(نص أطول داخل الـ commit b40426f.)*
2. **PR-A2** ← `offline/api-revocation-source` → base `main`
   عقد مصدر الإلغاء: `RevokedBy`/`revocationSource` (student/admin) على الحالة + كودات `OFFLINE_PACKAGE_REVOKED`/`OFFLINE_PACKAGE_NOT_OWNED` + migration + 7 اختبارات وحدة + تكامل.
3. **PR-A3** ← `offline/api-student-number` → base `main`
   رقم الطالب الجامعي (كيان+migration+DTOs) + العلامة المائية (اسم+رقم، الهاتف للتوافق فقط) + admin-web حقل التحرير/الإنشاء.
4. **PR-C** ← `offline/student-web-offline-followup` → base `offline/api-contracts` (بعد دمج A1–A3) أو `main` بعد دمجها
   مستهلكات الويب: مكتبة فردي/متعدد، أول-زيارة، حارس الخروج، المقياس الصادق، البانر، العلامة، إصلاح ghost — 928 اختبار.
5. **PR-B** ← `offline/android-offline-followup` → base `offline/api-contracts` (بعد دمج A1–A3) أو `main` بعد دمجها
   الأندروid: minSdk 29، لا-إخلاء، ملخص التخزين، تبديل الجلسة+backoff، لا-مسح-عند-401، حذف إلغاء المشرف — اختبارات JVM بانتظار CI.
6. (اختياري) **PR-Docs** ← `offline/followup-integration` → base `main`: كل ما سبق مدمجًا + مستندات المهمة — استخدمه لو أردت دفعة واحدة بدل الستة.

> ترتيب الدمج: A1 → A2 → A3 → C → B (أو مباشرة عبر PR-Docs). لا تدمج قبل CI الأخضر على رأس كل PR بدقة.

## 4) قبل الدمج — إلزامي

- تحقق أن كل check على GitHub يعود لنفس رأس الـ PR (SHA)، لا تشغيلات قديمة.
- **الدمج إلى main يطلق نشر الإنتاج تلقائيًا** (Render API من main + Vercel للويبَين). قررها صراحةً قبل أول دمج.
- أول دمج سيشغَّل migrations عند نشر API (عمودان nullable: `offline_package_records.revoked_by`, `students.student_number` — كلاهما له Down()).
- لا تستعمل أي bypass لإعدادات الفرع/المراجعات.

## 5) بعد الدمج

- تأكد من SHA الدمج + انتظر CI ما بعد الدمج على main.
- ابدأ `ANDROID_STUDIO_HANDOFF_GUIDE.md`.

## 6) الأمان

- **استبدل فورًا** كل توكن لُصق في المحادثات (GitHub/Vercel/Render/Neon) — أُنشئت كلها في نص عادي.
- لا تضع التوكن الجديد في محادثة؛ استخدم قناة حقن آمنة أو نفّذ الدفع بنفسك.
