# 01 — مراجعة المعمارية وبنية المشروع

## 1. طبيعة المشروع

PROCOMIC1 ليس تطبيق Android مستقلًا بواجهة تشغيل خاصة به؛ إنه مستودع امتداد مصدر عربي لمنظومة متوافقة مع Mihon/Tachiyomi، ويستخدم بنية Keiyoushi Extensions ومكوّنات البناء الخاصة بها.

المكوّن الوظيفي الرئيس هو امتداد ProComic الموجود في:

~~~text
src/ar/procomic/
~~~

ويتم إنتاج APK امتداد Android من خلال Gradle وKeiyoushi build logic. لذلك يجب عدم التعامل مع المشروع كما لو كان تطبيقًا عاديًا له Activity أو شاشات خاصة به.

## 2. خريطة الوحدات

| الوحدة | وظيفتها في البنية |
|---|---|
| src/ar/procomic | منطق مصدر ProComic وDTOs والفلاتر والـ JavaScript الخاص بالتقاط صفحات القارئ. |
| core | طبقة الخدمات المشتركة للشبكة وWebView والأدوات والـ helpers والاختبارات. |
| compiler | KSP processor لتوليد بيانات المصدر والـ metadata المطلوبة من الامتداد. |
| common | ملفات Android وProGuard المشتركة. |
| lib | وحدات مكتبات مساعدة مشتركة، عددها 16. |
| lib-multisrc | قوالب/مصادر متعددة المواقع، عددها 73. |
| gradle/build-logic | Plugins وTasks المخصصة لبناء وتوقيع وتوليد بيانات الامتدادات. |
| .github | Workflow وملفات قوالب القضايا وإعداد Renovate وسكربتات مساعدة. |

يستخدم ملف settings.gradle.kts تحميل مجلدات الامتدادات تحت src ومجلدات lib وlib-multisrc تلقائيًا. هذا يفسر الحجم الكبير للشجرة رغم وجود امتداد فردي واحد.

## 3. ملفات الامتداد النشط

| الملف | الحجم | المسؤولية |
|---|---:|---|
| Procomic.kt | 41,551 بايت تقريبًا | المصدر الرئيسي، الشبكة، الصفحات، جلسات WebView، اعتراض الطلبات وتجميع الصور. |
| Dto.kt | 6,748 بايت تقريبًا | نماذج استجابة API وتحويل الأعمال والفصول وبيانات الصفحات. |
| Filters.kt | 1,960 بايت تقريبًا | فلاتر النوع والحالة والسنة والترتيب والتصنيفات. |
| assets/slot.js | 3,546 بايت تقريبًا | قراءة DOM الخاصة بالقارئ واستخراج صورة الصفحة أو أجزائها. |
| build.gradle.kts | 540 بايت تقريبًا | تعريف اسم الامتداد وإصداره والمصدر والرابط والاعتماديات. |

وتوجد أيقونات launcher بخمس كثافات مختلفة.

## 4. إعداد الامتداد

ملف src/ar/procomic/build.gradle.kts يحدد:

- الاسم: ProComic.
- اللغة: ar.
- libVersion: 1.6.
- versionCode: 10.
- ContentWarning: MIXED.
- عنوان المصدر الأساسي: https://procomic.pro.
- رابط المرآة الثاني مستخدم داخل كود المصدر: https://procomic.net.
- deeplink hosts: procomic.pro وprocomic.net.
- اعتماديتان مباشرتان: lib:cronet وlib:imagedecoder.

بحسب VersionName logic في ExtensionPlugin، ينتج عن libVersion 1.6 وversionCode 10 الإصدار 1.6.10. وهذا يتوافق مع الاسم الذي استعمله Workflow عند تجهيز Artifact.

## 5. إعدادات Android وKotlin

من gradle/kei.versions.toml وAndroidBasePlugin.kt:

| الإعداد | القيمة |
|---|---:|
| minSdk | 26 |
| compileSdk | 37 |
| targetSdk | 37 |
| Java compatibility | 11 |
| Java في بيئة Workflow | 17 |

Java 17 هنا هي نسخة تشغيل Gradle في CI، بينما إعداد Java compatibility للمشروعات هو 11. لا ينبغي الخلط بينهما.

## 6. الاعتماديات ومسار البناء

- امتداد ProComic يطبق kei.plugins.extension.
- ExtensionPlugin يضيف Android application وKotlin serialization وKSP وKeiyoushi plugins.
- core يضيف أدوات الشبكة وWebView المشتركة.
- compiler يُستخدم بواسطة KSP.
- lib:cronet يضيف cronetRuntime من lib:cronetruntime ويجهز APK الخاص بوقت التشغيل كـ asset مولد.
- lib:imagedecoder يوفّر image decoder المستخدم عند تجميع أجزاء الصفحة.
- التطبيق لا يضم dependency metadata داخل APK وفق إعداد ExtensionPlugin.

تستخدم إعدادات الاعتماديات Version Catalog في gradle/libs.versions.toml وgradle/kei.versions.toml.

## 7. ملاحظات المعمارية

**نقاط إيجابية**
- فصل البيانات عن منطق المصدر: DTOs في ملف مستقل.
- فصل الفلاتر في Filters.kt.
- عزل منطق القارئ داخل ReaderSession بدل وضع جميع تفاصيل WebView في مسار تحميل الفصل.
- وجود وحدات مشتركة للشبكة والضغط وفك الصور بدل إعادة تنفيذها داخل المصدر.
- استخدام KSP وDSL لتعريف metadata وdeeplinks بدل كتابتها يدويًا في Manifest.

**نقاط تحتاج انتباهًا**
- مصدر ProComic يعتمد على تفاصيل DOM وAPI خاصة بالموقع؛ تغيّر الموقع قد يعطّل القارئ حتى لو ظل البناء ينجح.
- منطق القارئ كبير ومركّز في Procomic.kt؛ استخراج أجزاء نقية قابلة للاختبار سيكون مفيدًا، لكن ينبغي أن يتم تدريجيًا بعد إضافة اختبارات تغطي السلوك الحالي.
- وجود 73 وحدة multisrc لا يعني أنها جميعًا جزء من APK النهائي؛ يجب مراجعة dependency graph عند تغيير أي مكتبة مشتركة.

## 8. النتيجة

المعمارية متوافقة مع نموذج امتدادات Keiyoushi، والاعتماديات المباشرة المستخدمة من امتداد ProComic محددة. لا يظهر من الملفات التي تمت مراجعتها تعارض بنيوي يمنع البناء؛ ويؤكد ذلك نجاح assembleRelease في آخر تشغيل CI. تبقى جودة التشغيل الفعلي مرتبطة بتغيرات موقع ProComic، وهذا خارج ما يثبته نجاح Gradle وحده.
