# نشر ماسنجر شيعتي على Cloudflare (مجاني بلا بطاقة)

البنية: Worker واحد (API + WebSocket) + Durable Object للدفع الفوري + قاعدة D1 (SQLite).

## الخطوات (من لوحة Cloudflare)
1. أنشئ حساباً مجانياً في cloudflare.com (بلا بطاقة).
2. من القائمة: **Storage & Databases ← D1** ← Create database باسم `shiati-messenger`.
3. انسخ **Database ID** وأعطِه للوكيل ليضعه في `wrangler.toml` (أو عدّله بنفسك على GitHub).
4. من القائمة: **Workers & Pages ← Create application ← Connect to Git** ← اختر مستودع `ShiatiMessenger`.
   - أدخل مجلد الجذر: `cloudflare`
   - أمر البناء: `npx wrangler deploy` (يقرأ `wrangler.toml` تلقائياً، وفيه ربط D1 وDurable Object)
5. بعد أول نشر ناجح، افتح قاعدة D1 من اللوحة ← تبويب Console ← الصق محتوى `schema.sql` ونفّذه (ينشئ جداول users/messages/settings).
6. انسخ رابط الـ Worker (`https://shiati-messenger.<account>.workers.dev`) وضعْه في حقل «عنوان الخادم» بالتطبيق على الهاتفين.

## ملاحظات
- الخطة المجانية: 100,000 طلب/يوم للـ Workers، وD1 بحدود 5GB وملايين القراءات اليومية — أكثر من كافٍ لاستخدام شخصي.
- لا خادم يعمل بلا انقطاع: الـ Worker يستيقظ فوراً عند كل طلب (بلا نوم).
- كلمة مرور الجلسات (TOKEN_SECRET) تُولَّد وتُحفظ في جدول settings عند أول تشغيل تلقائياً.
- تحديث الكود لاحقاً: أي push جديد للمستودع يعيد النشر تلقائياً عبر Workers Builds.
