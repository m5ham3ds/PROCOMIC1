# 02 — مراجعة Gradle وGitHub Actions

## 1. إعداد Gradle

| الإعداد | القيمة المرصودة |
|---|---|
| Gradle Wrapper | 9.9.0 |
| Android Gradle Plugin | 9.5.1 |
| Kotlin Gradle Plugin | 2.4.10 |
| KSP | 2.3.9 |
| ktlint | 1.8.0 |
| Spotless | 8.10.1 |
| OkHttp | 5.4.0 |
| Java compatibility | 11 |
| Java runner | 17 |

إعدادات gradle.properties تتضمن:
- org.gradle.caching=true.
- org.gradle.configuration-cache=true.
- org.gradle.configureondemand=true.
- org.gradle.parallel=true.
- org.gradle.jvmargs=-Xmx6144m.
- ksp.incremental=false.

هذه الإعدادات تفضّل البناء المتوازي واستخدام الذاكرة والتخزين المؤقت. قيمة heap البالغة 6GB قد تكون ثقيلة على بيئات التطوير محدودة الذاكرة، لذا ينبغي ضبطها محليًا حسب قدرة الجهاز دون تغيير إعداد المستودع عشوائيًا.

## 2. Workflow الموجود

الملف الوحيد تحت .github/workflows هو:

~~~text
.github/workflows/build_simple.yml
~~~

الاسم: Build ProComic Extension.

المحفزات الحالية:
- push إلى main.
- workflow_dispatch اليدوي.

لا يوجد pull_request trigger.

الخطوات الفعلية:
1. actions/checkout@v4.
2. إعداد Temurin Java 17 عبر actions/setup-java@v4.
3. جعل gradlew قابلًا للتنفيذ.
4. تشغيل ./gradlew spotlessApply.
5. بناء :src:ar:procomic:assembleRelease.
6. البحث عن APK واحد بالضبط والتحقق من أنه غير فارغ.
7. نسخه إلى dist/ProComic-AR-1.6.10.apk وحساب SHA-256.
8. رفع الملف عبر actions/upload-artifact@v4 لمدة 7 أيام.

## 3. نتيجة آخر تشغيل موثقة

| البند | القيمة |
|---|---|
| Workflow run | 44661089974 |
| Run number | 2 |
| Job | build |
| Commit | 6306b443d9f5e4832a4a0f7e88bf32e020033581 |
| تاريخ التشغيل | 20 نوفمبر 2026 |
| النتيجة | success |
| Build task | :src:ar:procomic:assembleRelease |
| Artifact | ProComic-AR-1.6.10 |
| Artifact ID | 14595093536 |
| حجم Artifact ZIP | 132,169 bytes |
| مدة spotlessApply | نحو 2m 15s |
| مدة assembleRelease | نحو 1m 2s |

أكد سجل الوظيفة نجاح جميع الخطوات الثماني، بما فيها تجهيز APK ورفعه. وظهر في سجل الرفع SHA-256 لحزمة Artifact ZIP:

~~~text
e5d2dbaf2ed3ba5c24ad1ddcdef6c9bb932cd73ec36cd74b059bca590dfe26b7
~~~

هذه بصمة ZIP المرفوع كما ذكرها upload-artifact، وليست بصمة APK الداخلية. لم تعد واجهة artifacts تعرض ملفًا متاحًا عند الفحص في 11 ديسمبر؛ ومدة الاحتفاظ المحددة في Workflow هي 7 أيام، لذلك لا يمكن اعتبار Artifact القديم رابط تنزيل صالحًا الآن.

رابط التشغيل:
https://github.com/m5ham3ds/PROCOMIC1/actions/runs/44661089974

## 4. ما الذي لم ينفذه Workflow؟

نجاح التشغيل يثبت نجاح Spotless ثم assembleRelease وتجهيز Artifact. لكنه لا يثبت تنفيذ الآتي:

- core:test أو اختبارات وحدة أخرى.
- lintRelease للامتداد.
- فحص التطبيق على جهاز Android أو داخل Mihon.
- اختبار الوصول الحي إلى موقع ProComic.
- اختبار تصفح فصل كامل وتنزيل كل صفحاته.
- اختبار كل حالات التحويل بين procomic.pro وprocomic.net.
- نشر GitHub Release أو تحديث فهرس repo/index.pb.

كما أن ExtensionPlugin يضبط lint.checkReleaseBuilds=false، ولا يضيف Workflow مهمة lint مستقلة.

## 5. تحذيرات ظهرت في سجل التشغيل

### تقادم الإجراءات

ظهر تحذير مباشر بأن actions/setup-java@v4 متقادم ولن يتلقى تحديثات، مع توصية في السجل بالانتقال إلى @v5. كما أظهر runner أن actions/checkout@v4 وactions/setup-java@v4 وactions/upload-artifact@v4 تستهدف Node.js 20، وأنها تُجبر على التشغيل باستخدام Node.js 24 بسبب تقادم Node 20.

**الإجراء:** تحديث الإجراءات إلى إصدارات مدعومة بعد التحقق من توافقها، وتثبيت SHA كامل للإجراءات الحساسة عند اعتماد سياسة تقوية سلسلة الإمداد.

### تحذيرات Gradle

ظهر بعد مهام Spotless وبعد assembleRelease:

~~~text
Deprecated Gradle features were used in this build,
making it incompatible with Gradle 10.
~~~

نجاح البناء الحالي لا يلغي هذا التحذير. يجب تشغيل البناء مع --warning-mode all في مراجعة مستقلة لتحديد مصدر كل تحذير، سواء كان من build logic أو plugin خارجي أو سكربت المشروع.

## 6. ملاحظة Spotless مهمة

الـ build logic يحدد spotlessApply محليًا وspotlessCheck عند وجود CI=true. لكن Workflow نفسه يشغّل spotlessApply أولًا، أي إنه قد يغيّر ملفات checkout قبل اختبار التنسيق والبناء. لذلك قد ينجح البناء على نسخة منسقة داخل runner تختلف عن محتوى commit الأصلي إذا كانت هناك تغييرات تنسيق مطلوبة.

**التوصية:** اجعل CI تحققًا فقط: أزل خطوة spotlessApply من Workflow، ثم شغّل spotlessCheck والبناء. نفّذ spotlessApply محليًا/في تغيير منفصل عند الحاجة، ثم التزم بالتغييرات قبل CI.

## 7. تقوية Workflow المقترحة

1. إضافة pull_request إلى main.
2. تعريف permissions صراحةً، والحد الأدنى المتوقع هو contents: read.
3. تشغيل spotlessCheck دون تعديل ملفات checkout.
4. إضافة :core:test.
5. إضافة lintRelease للامتداد إذا كان هدف Android Lint مطلوبًا، والتحقق من أن إعدادات المشروع لا تعطل المهمة.
6. إضافة timeout-minutes وconcurrency لتفادي تراكم التشغيلات.
7. استخدام Gradle cache أو setup-gradle بصورة مضبوطة.
8. رفع Artifact مع توثيق منفصل لبصمة APK وبصمة ZIP.
9. إضافة خطوة نشر إصدار فقط عند وجود متطلبات نشر واضحة، بدل اعتبار Artifact المؤقت بديلًا عن Release دائم.

## 8. التوقيع والنشر

ExtensionPlugin يختار signingkey.jks مع متغيرات البيئة KEY_STORE_PASSWORD وALIAS وKEY_PASSWORD عند وجود ملف المفتاح؛ وإلا يستخدم debug signing config. ملف signingkey.jks غير موجود ضمن الشجرة المفحوصة، وWorkflow الحالي لا يحتوي خطوة لإنشائه، لذا فإن بناء CI الحالي لا يثبت استخدام مفتاح Release مخصص.

لا توجد GitHub Releases منشورة، ولا يظهر في المستودع مسار نشر لفهرس repo/index.pb. يجب حسم طريقة التوزيع المستهدفة قبل إعلان هذا البناء كتوزيع نهائي للمستخدمين.

## 9. النتيجة

**البناء الحالي ناجح ومثبت بالأدلة.** أكبر فجوات CI هي عدم البناء على Pull Requests، وعدم تشغيل الاختبارات وLint، واستخدام خطوة تنسيق تعدّل checkout قبل البناء، إضافة إلى تحذيرات تقادم actions وGradle. لا توجد حاجة لتغيير كود المصدر لإثبات نجاح البناء السابق؛ المطلوب هو رفع مستوى بوابة التحقق.
