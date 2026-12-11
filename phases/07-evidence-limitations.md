# 07 — الأدلة وحدود الفحص

## 1. مرجع الفحص

- المستودع: https://github.com/m5ham3ds/PROCOMIC1
- الفرع: main.
- commit: 6306b443d9f5e4832a4a0f7e88bf32e020033581.
- تاريخ إعداد التقارير: 11 ديسمبر 2026.
- المقارنة مع commit السابق: f9d2d415073260c84058673986f815c6dd0e1286.

## 2. مصادر الأدلة

### بيانات GitHub

تمت مراجعة:
- Repository metadata.
- قائمة الفروع.
- Git tree recursive.
- قائمة commits ومقارنة آخر commit مع سابقه.
- قائمة Pull Requests وIssues.
- قائمة Releases وTags.
- آخر Workflow run المرتبط بالـ commit.
- Jobs وSteps وLogs الخاصة بالتشغيل.
- Commit combined status.

### ملفات المشروع

تمت قراءة الملفات الأساسية التالية:
- README.md.
- AGENTS.md.
- build.gradle.kts.
- settings.gradle.kts.
- gradle.properties.
- gradle/wrapper/gradle-wrapper.properties.
- gradle/libs.versions.toml.
- gradle/kei.versions.toml.
- gradle/build-logic/build.gradle.kts.
- AndroidBasePlugin.kt.
- ExtensionPlugin.kt.
- SpotlessPlugin.kt.
- Kotlin.kt.
- src/ar/procomic/build.gradle.kts.
- Procomic.kt.
- Dto.kt.
- Filters.kt.
- assets/slot.js.
- core/build.gradle.kts.
- compiler/build.gradle.kts.
- lib/cronet/build.gradle.kts.
- lib/imagedecoder/build.gradle.kts.
- common/AndroidManifest.xml.
- .gitignore.
- .github/renovate.json.
- .github/workflows/build_simple.yml.
- عينة من اختبارات core وملفات CONTRIBUTING.md ذات الصلة.

### أدلة CI

Workflow run:
https://github.com/m5ham3ds/PROCOMIC1/actions/runs/44661089974

Artifact المذكور في السجل:
https://github.com/m5ham3ds/PROCOMIC1/actions/runs/44661089974/artifacts/14595093536

سجل التشغيل يثبت نجاح:
- spotlessApply.
- assembleRelease.
- فحص وجود APK واحد.
- التحقق من أن APK غير فارغ.
- رفع Artifact.

كما يثبت وجود تحذير setup-java@v4 وتحذير Gradle المرتبط بالتوافق مع Gradle 10.

## 3. القيود التي يجب عدم إخفائها

1. تعذر استنساخ المستودع إلى بيئة فحص محلية بسبب فشل DNS عند الوصول إلى github.com. لذلك لم تُشغّل أوامر Gradle محليًا خلال هذا التدقيق.
2. لم يُنفذ اختبار حي ضد procomic.pro أو procomic.net.
3. لم يُثبت تشغيل القارئ على هاتف أو داخل Mihon.
4. Artifact الذي رفعه تشغيل 20 نوفمبر كان محددًا بمدة احتفاظ 7 أيام، ولم تعد واجهة artifacts تعرضه كملف متاح عند الفحص في 11 ديسمبر؛ لذلك لم يتم تنزيل APK وفحص توقيعه أو تثبيته.
5. لم يُجرَ فحص SAST أو SCA مستقل على كل الملفات وكل تاريخ Git، ولم تُستخرج SBOM.
6. شجرة جميع الملفات فُحصت بنيويًا، وجرى التركيز التفصيلي على الامتداد النشط والاعتماديات ومسار البناء والاختبارات ذات الصلة. لم تتم مراجعة كل سطر من جميع وحدات core و73 وحدة multisrc والمكتبات المشتركة التي لا يعتمد عليها ProComic مباشرة.
7. لم تظهر نتائج commit status منفصلة في استعلام combined status، رغم وجود Workflow run ناجح. لذلك تم الاستناد إلى Run وJob logs لا إلى Status context مستقل.
8. نتائج CI تخص commit 6306b443 ولا تثبت أن أي تغيير لاحق أو التعديلات التوثيقية الحالية قد بنيت بعد ذلك التشغيل.

## 4. كيفية تفسير الحكم النهائي

- عبارة **البناء ناجح** تعني أن سجل GitHub Actions أنهى assembleRelease وتجهيز Artifact ورفعه بنجاح عند commit المحدد.
- عبارة **لا توجد اختبارات ProComic** تعني عدم وجود ملفات اختبار مخصصة للمصدر ضمن الشجرة، لا تعني أن كل وظائف المصدر معطوبة.
- عبارة **لا توجد ثغرة مؤكدة** لا تعني أن المستودع خالٍ من الثغرات؛ لم يُشغّل ماسح ثغرات شامل.
- عبارة **القارئ يحتاج اختبارًا حيًا** تعني أن نجاح Kotlin compilation لا يختبر DOM وAPI وسلوك WebView الفعلي للموقع.

## 5. التحقق بعد إضافة التقارير

بعد رفع هذا المجلد ينبغي التحقق من:
1. وجود كل ملفات phases على main.
2. أن محتوى الملفات يعكس commit المرجعي الذي فُحص.
3. أن التغيير اقتصر على إضافة التقارير.
4. أن commit التوثيق الجديد لم يُخلط مع إصلاح وظيفي أو تغيير بناء.

يجب تشغيل Workflow مرة أخرى على commit التوثيق إذا كانت سياسة CI الحالية ستلتقط كل push إلى main. وحتى نجاحه، لا تُنسب نتيجة بناء 20 نوفمبر إلى commit التوثيق الجديد.
