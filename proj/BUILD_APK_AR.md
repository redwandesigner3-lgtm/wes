# طريقة الحصول على APK

## الطريقة 1: GitHub (بدون تثبيت أي شيء)
1. أنشئ مستودعاً جديداً على github.com (Private مناسب).
2. ارفع كل محتويات مجلد المشروع (بما فيه المجلد المخفي .github وملف debug.keystore).
3. افتح تبويب Actions ← Build APK ← انتظر 5–10 دقائق.
4. من صفحة التشغيل نزّل Artifact باسم CineLog-debug-apk (بداخله ملف app-debug.apk).
5. انقل الملف للهاتف وثبّته (فعّل "التثبيت من مصادر غير معروفة").

## الطريقة 2: Android Studio
افتح مجلد المشروع ← Build ← Build Bundle(s)/APK(s) ← Build APK(s).
الملف في: app/build/outputs/apk/debug/app-debug.apk
