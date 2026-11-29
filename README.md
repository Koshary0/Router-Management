# ZTE Router Studio — إدارة راوتر ZXHN H108N V2.5

تطبيق أندرويد لإدارة راوتر **ZTE ZXHN H108N V2.5** من الهاتف، عبر صفحات الإدارة
الخاصة بالراوتر نفسه (`getpage.gch`). التطبيق مبني بـ Kotlin و Jetpack Compose.

## ماذا يفعل التطبيق؟

- **تسجيل الدخول** إلى صفحة الراوتر، مع دعم وضعَي كلمة المرور في الفيرموير:
  - SHA-256 + Salt (رقم عشوائي) عندما يدعمه الفيرموير.
  - نموذج ZTE القياسي (كلمة المرور كما هي) في الفيرموير الأقدم.
- **تبويب الحالة (Router):** إحصائيات خط DSL — سرعة التحميل/الرفع الحالية والقصوى،
  SNR و Attenuation (تُقرأ من قيم `Transfer_meaning` في صفحة `status_dsl_info_t.gch`)،
  مع مؤقّت لمدة الجلسة.
- **تبويب الأجهزة (Devices):** قائمة عملاء DHCP المتصلين (الاسم، IP، MAC، مدة الإيجار)
  من صفحة `net_dhcp_dynamic_t.gch`.
- **حظر جهاز بالـ MAC:** إرسال قاعدة MAC Filter من صفحة `sec_macfilter_t.gch`.
- **تبويب الطرفية (Terminal):** سجل حي بكل طلبات الشبكة ونتائجها (محفوظ بحد أقصى
  300 سطر)، مع زر لعرض مفاتيح DSL الخام وزر لمسح السجل.
- **تبويب الإعدادات (Settings):** عنوان البوابة (Gateway IP)، اسم المستخدم، كلمة المرور،
  الاتصال/قطع الاتصال، و**إعادة تشغيل الراوتر** من صفحة `manager_dev_conf_t.gch`.

## الراوتر المدعوم

- ZTE ZXHN H108N V2.5 فقط (صفحات `.gch` وواجهة `Frm_Logintoken`).
- قد يعمل جزئيًا مع موديلات ZTE مشابهة بنفس الواجهة، لكنه غير مختبَر عليها.

## البناء (Build)

### GitHub Actions (الأسهل)

عند كل Push إلى `main`/`master` يقوم workflow في `.github/workflows/build-apk.yml`
بـ: تشغيل اختبارات الوحدة، تشغيل Lint (تقريري)، بناء `assembleRelease`، رفع الـ APK
كـ Artifact، ونشره في Releases تحت اسم `latest`.

> ملحوظة: الـ APK الناتج **غير موقّع** (انظر قسم الأمان). وقّعه بمفتاحك قبل التوزيع.

### Android Studio

1. افتح المشروع في Android Studio (Ladybug أو أحدث) — سيولّد الـ Gradle Wrapper
   تلقائيًا ويزامن المشروع.
2. أو من الطرفية بعد توليد الـ Wrapper مرة واحدة:
   ```bash
   gradle wrapper        # مرة واحدة فقط، لتوليد gradlew و gradle-wrapper.jar
   ./gradlew testDebugUnitTest
   ./gradlew assembleRelease
   ```

المشروع يحتوي `gradle/wrapper/gradle-wrapper.properties` (Gradle 8.9) لكن ملف
`gradle-wrapper.jar` والسكربتات تُولّد بأمر `gradle wrapper` أو بفتح المشروع في
Android Studio، ولا تُكتب يدويًا.

### المتطلبات

- JDK 17
- Android SDK — compileSdk/targetSdk 35، minSdk 24
- AGP 8.7.3، Kotlin 2.0.21، Compose BOM 2024.12.01

## ملاحظات الأمان (مهم)

- **TLS قديم عن قصد:** فيرموير هذا الراوتر لا يتكلم إلا TLS 1.0 بـ Cipher Suites
  كلاسيكية، لذلك يستخدم التطبيق BouncyCastle JSSE مع Socket Factory مخصص، ويعطّل
  قيد `jdk.tls.disabledAlgorithms` داخل عملية التطبيق. هذا يضعف سياسة TLS على
  مستوى العملية كلها، وهو مقبول هنا فقط لأن التطبيق لا يتصل إلا براوتر المستخدم
  على شبكته المحلية. **لا تعيد استخدام هذا الكود للاتصال بأي خادم على الإنترنت.**
  شهادة الراوتر ذاتية التوقيع، لذا يستخدم العميل Trust Manager خاصًا بالراوتر فقط.
- **كلمة المرور محفوظة مشفّرة:** تُخزّن بيانات الاتصال في
  `EncryptedSharedPreferences` (مفتاح AES-256 في Android Keystore) عبر كلاس
  `data/RouterPreferences.kt`، مع خيار "تذكّر كلمة المرور" — عند إيقافه لا تُحفظ
  كلمة المرور على الجهاز إطلاقًا. الإصدارات القديمة كانت تحفظها بنص صريح؛ يتم
  ترحيل القيم القديمة تلقائيًا وحذف النسخة الصريحة عند أول تشغيل.
- **بناء Release غير موقّع افتراضيًا:** سابقًا كان يُوقّع بمفتاح Debug — تمت إزالة
  ذلك. للتوقيع بمفتاحك، أنشئ Keystore خارج المستودع ومرّر بياناته من متغيرات
  بيئة/خصائص Gradle كما هو موضّح في تعليق `app/build.gradle.kts`. لا ترفع أي
  Keystore أو كلمات مرور إلى Git.
- **Cleartext مقيّد:** حركة HTTP الصريحة مسموحة فقط لقائمة عناوين بوابات خاصة
  شائعة في `network_security_config.xml` (أندرويد لا يدعم CIDR في هذا الملف، لذا
  العناوين مذكورة صراحة). و `allowBackup=false` في الـ Manifest.
- الاتصال بالراوتر يُربط بشبكة Wi-Fi عند توفرها (Wi-Fi binding) حتى لا تُوجّه
  الطلبات عبر بيانات الهاتف.

## بنية المشروع

```
app/src/main/java/com/example/ztemanager/
├── MainActivity.kt            # نقطة دخول رفيعة فقط (Activity + setContent)
├── data/
│   └── RouterPreferences.kt   # حفظ الإعدادات (مشفر) + ترحيل البيانات القديمة
├── network/
│   ├── ZteRouterClient.kt     # عميل HTTP: تسجيل دخول، DSL، DHCP، حظر MAC، إعادة تشغيل
│   └── RouterParsers.kt       # دوال نقية قابلة للاختبار: parsing، SHA-256، normalizeHost
└── ui/
    ├── RouterStudioApp.kt     # الجذر: التبويبات + شريط التنقل + الحوارات
    ├── RouterViewModel.kt     # كل الحالة والمنطق (سجل الطرفية بحد 300 سطر)
    ├── components/
    │   └── StudioComponents.kt
    ├── tabs/
    │   ├── StatusTab.kt
    │   ├── DevicesTab.kt      # + DeviceActionModal
    │   ├── TerminalTab.kt
    │   └── SettingsTab.kt
    └── theme/Theme.kt         # لوحة الألوان (لم تتغير)
app/src/test/                  # اختبارات وحدة لـ RouterParsers
```

## English summary

Android app (Kotlin + Jetpack Compose) to manage a **ZTE ZXHN H108N V2.5** router:
login (SHA-256+salt or plain ZTE form), DSL telemetry, DHCP client list, MAC
blocking, reboot, and a live terminal log. The router's legacy firmware requires
**TLS 1.0 via BouncyCastle** — kept intentionally for LAN-only use. Passwords are
stored with EncryptedSharedPreferences; release builds are unsigned by default.
Build with Android Studio or GitHub Actions (`./gradlew assembleRelease` after a
one-time `gradle wrapper`).
