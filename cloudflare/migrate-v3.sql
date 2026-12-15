-- ترحيل v3: المالك/الحظر/التحقق بالبريد أو الهاتف
-- ينفَّذ مرة واحدة على قاعدة D1 الحالية من لوحة Cloudflare (Console)،
-- أو تلقائياً عند أول طلب بعد النشر (ensureSchema في Worker). آمن للتكرار جزئياً:
-- إن أظهر أحد أوامر ALTER خطأ "duplicate column" فتجاهله وأكمل الباقي.
ALTER TABLE users ADD COLUMN role TEXT NOT NULL DEFAULT 'user';
ALTER TABLE users ADD COLUMN status TEXT NOT NULL DEFAULT 'active';
ALTER TABLE users ADD COLUMN contact_verified INTEGER NOT NULL DEFAULT 0;
UPDATE users SET contact_verified=1 WHERE email IS NOT NULL OR phone IS NOT NULL;
